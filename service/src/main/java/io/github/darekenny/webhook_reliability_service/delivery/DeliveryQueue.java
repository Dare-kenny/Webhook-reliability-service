package io.github.darekenny.webhook_reliability_service.delivery;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.jooq.DSLContext;
import org.jooq.Field;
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

/**
 * The deliveries table used as a job queue. All times come from the database clock, so workers with
 * different clocks still agree on what is due.
 */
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

	DeliveryQueue(DSLContext db, JsonMapper json, WebhookProperties properties) {
		this.db = db;
		this.json = json;
		this.settings = properties.delivery();
		this.backoff = new Backoff(this.settings.baseDelay(), this.settings.maxDelay());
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

	/**
	 * Takes up to {@code limit} due deliveries. SKIP LOCKED lets several workers claim at once without
	 * waiting for, or double-claiming, each other's rows. The transaction ends before any HTTP call.
	 */
	@Transactional
	public List<Job> claim(int limit) {
		var due = this.db.select(DELIVERIES.ID)
			.from(DELIVERIES)
			.where(DELIVERIES.STATUS.in(DSL.inline(PENDING), DSL.inline(DELIVERING)))
			.and(DELIVERIES.DUE_AT.le(NOW))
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

	/**
	 * Saves the result of an attempt. A worker whose lease ran out may still finish later; by then
	 * attempt_count has moved on, so its update matches nothing and cannot undo the new owner's work.
	 */
	@Transactional
	public void finish(Job job, DeliveryResult result) {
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
		// The floor stops a busy loop when the only due rows are locked by another worker.
		Duration floor = Duration.ofMillis(50);
		if (wait.compareTo(floor) < 0) {
			return floor;
		}
		return wait.compareTo(this.settings.maxIdle()) < 0 ? wait : this.settings.maxIdle();
	}

	private static Field<OffsetDateTime> fromNow(Duration duration) {
		return NOW.plus(DayToSecond.valueOf(duration));
	}

}
