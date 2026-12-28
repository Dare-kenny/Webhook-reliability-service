package io.github.darekenny.webhook_reliability_service.delivery;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import io.github.darekenny.webhook_reliability_service.monitoring.Metrics;
import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record1;
import org.jooq.Select;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.jooq.types.DayToSecond;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERY_ATTEMPTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;

/** The deliveries table used as a job queue. All times come from the database clock, so that every worker
 * agrees on what is due. */
@Component
public class DeliveryQueue {

	private static final String PENDING = "PENDING";

	private static final String DELIVERING = "DELIVERING";

	private static final String SUCCEEDED = "SUCCEEDED";

	private static final String DEAD = "DEAD";

	/** clock_timestamp() rather than now(), which stands still inside a transaction. */
	private static final Field<OffsetDateTime> NOW = DSL.field("clock_timestamp()",
			SQLDataType.TIMESTAMPWITHTIMEZONE);

	private static final TypeReference<Map<String, String>> HEADERS = new TypeReference<>() {
	};

	private final DSLContext db;

	private final JsonMapper json;

	private final WebhookProperties.Delivery settings;

	private final Backoff backoff;

	private final Semaphore signal = new Semaphore(0);

	DeliveryQueue(DSLContext db, JsonMapper json, WebhookProperties properties, Metrics metrics) {
		this.db = db;
		this.json = json;
		this.settings = properties.delivery();
		this.backoff = new Backoff(this.settings.baseDelay(), this.settings.maxDelay());
		metrics.watch("waiting.now", this, queue -> queue.backlog().now());
		metrics.watch("waiting.retry", this, queue -> queue.backlog().later());
		metrics.watch("waiting.late.seconds", this, queue -> queue.backlog().late().toMillis() / 1000.0);
	}

	/** attemptNumber also proves ownership: see {@link #finish}. */
	record Job(UUID deliveryId, int attemptNumber, UUID eventId, String targetUrl, Map<String, String> headers,
			byte[] body) {
	}

	public UUID add(UUID eventId) {
		UUID id = UUID.randomUUID();
		this.db.insertInto(DELIVERIES).set(DELIVERIES.ID, id).set(DELIVERIES.EVENT_ID, eventId).execute();
		return id;
	}

	/** Wakes the dispatcher. Call it after the change is committed. */
	public void signal() {
		this.signal.release();
	}

	void awaitSignal(Duration timeout) throws InterruptedException {
		if (this.signal.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
			this.signal.drainPermits(); // One look at the table covers every signal so far.
		}
	}

	/** Takes up to {@code limit} due deliveries. SKIP LOCKED lets several workers claim at once without waiting or
	 * claiming a row twice. The transaction ends before any HTTP call. */
	@Transactional
	public List<Job> claim(int limit) {
		var isDue = DELIVERIES.STATUS.in(DSL.inline(PENDING), DSL.inline(DELIVERING)).and(DELIVERIES.DUE_AT.le(NOW));
		var due = this.db.select(DELIVERIES.ID)
			.from(DELIVERIES)
			// Looks repeated, but Postgres rechecks only these conditions if a row changed while locking it.
			.where(isDue)
			.and(DELIVERIES.ID.in(withinUserLimits(isDue)))
			.orderBy(DELIVERIES.DUE_AT)
			.limit(limit)
			.forUpdate()
			.skipLocked()
			.fetch(DELIVERIES.ID);
		if (due.isEmpty()) {
			return List.of();
		}
		// Only a worker that died on its last attempt leaves a due row with no attempts left.
		this.db.update(DELIVERIES)
			.set(DELIVERIES.STATUS, DEAD)
			.set(DELIVERIES.FINISHED_AT, NOW)
			.where(DELIVERIES.ID.in(due))
			.and(DELIVERIES.ATTEMPT_COUNT.ge(this.settings.maxAttempts()))
			.execute();
		this.db.update(DELIVERIES)
			.set(DELIVERIES.STATUS, DELIVERING)
			.set(DELIVERIES.ATTEMPT_COUNT, DELIVERIES.ATTEMPT_COUNT.plus(1))
			.set(DELIVERIES.DUE_AT, fromNow(this.settings.lease()))
			.where(DELIVERIES.ID.in(due))
			.and(DELIVERIES.STATUS.ne(DEAD))
			.execute();
		var claimed = DELIVERIES.ID.in(due).and(DELIVERIES.STATUS.eq(DELIVERING));
		this.db.insertInto(DELIVERY_ATTEMPTS, DELIVERY_ATTEMPTS.DELIVERY_ID, DELIVERY_ATTEMPTS.ATTEMPT_NUMBER)
			.select(this.db.select(DELIVERIES.ID, DELIVERIES.ATTEMPT_COUNT).from(DELIVERIES).where(claimed))
			.execute();
		return this.db
			.select(DELIVERIES.ID, DELIVERIES.ATTEMPT_COUNT, EVENTS.ID, ENDPOINTS.TARGET_URL, EVENTS.HEADERS,
					EVENTS.BODY)
			.from(DELIVERIES)
			.join(EVENTS)
			.on(EVENTS.ID.eq(DELIVERIES.EVENT_ID))
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(claimed)
			.fetch(r -> new Job(r.value1(), r.value2(), r.value3(), r.value4(),
					this.json.readValue(r.value5().data(), HEADERS), r.value6()));
	}

	/** The due deliveries within each user's share: their place in the user's line, plus what is already in progress.
	 * Without this, one user's slow server could take every slot. */
	private Select<Record1<UUID>> withinUserLimits(Condition isDue) {
		var line = DSL
			.select(DELIVERIES.ID, ENDPOINTS.USER_ID,
					DSL.rowNumber()
						.over(DSL.partitionBy(ENDPOINTS.USER_ID).orderBy(DELIVERIES.DUE_AT, DELIVERIES.ID))
						.as("place"))
			.from(DELIVERIES)
			.join(EVENTS)
			.on(EVENTS.ID.eq(DELIVERIES.EVENT_ID))
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(isDue)
			.asTable("line");
		var busy = DSL.select(ENDPOINTS.USER_ID, DSL.count().as("in_progress"))
			.from(DELIVERIES)
			.join(EVENTS)
			.on(EVENTS.ID.eq(DELIVERIES.EVENT_ID))
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(DELIVERIES.STATUS.eq(DSL.inline(DELIVERING)))
			.and(DELIVERIES.DUE_AT.gt(NOW))
			.groupBy(ENDPOINTS.USER_ID)
			.asTable("busy");
		var inProgress = DSL.coalesce(busy.field("in_progress", Integer.class), DSL.inline(0));
		return DSL.select(line.field(DELIVERIES.ID))
			.from(line)
			.leftJoin(busy)
			.on(busy.field(ENDPOINTS.USER_ID).eq(line.field(ENDPOINTS.USER_ID)))
			.where(line.field("place", Integer.class).plus(inProgress).le(this.settings.concurrencyPerUser()));
	}

	/** Saves the result of an attempt. If a worker finishes after losing its lease, attempt_count has moved on, so
	 * its update matches nothing and cannot undo the new owner's work. */
	@Transactional
	public void finish(Job job, CallResult result) {
		this.db.update(DELIVERY_ATTEMPTS)
			.set(DELIVERY_ATTEMPTS.FINISHED_AT, NOW)
			.set(DELIVERY_ATTEMPTS.STATUS_CODE, result.statusCode())
			.set(DELIVERY_ATTEMPTS.ERROR, result.error())
			.set(DELIVERY_ATTEMPTS.RESPONSE_SNIPPET, result.responseSnippet())
			.where(DELIVERY_ATTEMPTS.DELIVERY_ID.eq(job.deliveryId()))
			.and(DELIVERY_ATTEMPTS.ATTEMPT_NUMBER.eq(job.attemptNumber()))
			.execute();

		var stillOwned = DELIVERIES.ID.eq(job.deliveryId())
			.and(DELIVERIES.STATUS.eq(DELIVERING))
			.and(DELIVERIES.ATTEMPT_COUNT.eq(job.attemptNumber()));
		if (result.succeeded() || job.attemptNumber() >= this.settings.maxAttempts()) {
			this.db.update(DELIVERIES)
				.set(DELIVERIES.STATUS, result.succeeded() ? SUCCEEDED : DEAD)
				.set(DELIVERIES.FINISHED_AT, NOW)
				.where(stillOwned)
				.execute();
		}
		else {
			this.db.update(DELIVERIES)
				.set(DELIVERIES.STATUS, PENDING)
				.set(DELIVERIES.DUE_AT, fromNow(this.backoff.after(job.attemptNumber())))
				.where(stillOwned)
				.execute();
		}
	}

	/** How long until something is due, or max-idle if nothing is waiting. */
	Duration untilNextDue() {
		OffsetDateTime[] times = this.db.select(DSL.min(DELIVERIES.DUE_AT), NOW)
			.from(DELIVERIES)
			.where(DELIVERIES.STATUS.in(DSL.inline(PENDING), DSL.inline(DELIVERING)))
			.fetchSingle(r -> new OffsetDateTime[] { r.value1(), r.value2() });
		if (times[0] == null) {
			return this.settings.maxIdle();
		}
		Duration wait = Duration.between(times[1], times[0]);
		if (!wait.isPositive()) {
			// Due but not claimed: its user is at their limit, or another worker holds it. A finished
			// delivery sends a signal, so this is only a fallback.
			return Duration.ofSeconds(1);
		}
		return wait.compareTo(this.settings.maxIdle()) < 0 ? wait : this.settings.maxIdle();
	}

	/** {@code late} is how long the oldest one has been due. Deliveries being sent are in neither count. */
	record Backlog(int now, int later, Duration late) {
	}

	Backlog backlog() {
		var isDue = DELIVERIES.DUE_AT.le(NOW);
		return this.db
			.select(DSL.count().filterWhere(isDue),
					DSL.count().filterWhere(DELIVERIES.STATUS.eq(DSL.inline(PENDING)).andNot(isDue)),
					DSL.min(DELIVERIES.DUE_AT).filterWhere(isDue), NOW)
			.from(DELIVERIES)
			.where(DELIVERIES.STATUS.in(DSL.inline(PENDING), DSL.inline(DELIVERING)))
			.fetchSingle(r -> new Backlog(r.value1(), r.value2(),
					r.value3() == null ? Duration.ZERO : Duration.between(r.value3(), r.value4())));
	}

	private static Field<OffsetDateTime> fromNow(Duration duration) {
		return NOW.plus(DayToSecond.valueOf(duration));
	}

}
