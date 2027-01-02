package io.github.darekenny.webhook_reliability_service.attack;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_REQUESTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_RESULTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_RUNS;

/** Stores runs and their results, and enforces the limits. */
@Service
public class AttackRuns implements SmartLifecycle {

	public enum Outcome {

		PASSED, FAILED, CHECK_YOURSELF, SKIPPED

	}

	/** Far longer than a run can take. One this old lost its thread without a restart. */
	private static final Duration ABANDONED = Duration.ofMinutes(30);

	private static final int LISTED = 50;

	private final DSLContext db;

	private final TransactionTemplate transaction;

	private final int runsPerDay;

	AttackRuns(DSLContext db, TransactionTemplate transaction, WebhookProperties properties) {
		this.db = db;
		this.transaction = transaction;
		this.runsPerDay = properties.attacks().runsPerDay();
	}

	/** One line in the list of runs. The numbers count tests by outcome. */
	public record Summary(UUID id, String status, String problem, OffsetDateTime startedAt, OffsetDateTime finishedAt,
			int passed, int failed, int checkYourself, int skipped) {
	}

	public record Report(UUID id, UUID endpointId, String status, String problem, OffsetDateTime startedAt,
			OffsetDateTime finishedAt, List<Result> results) {
	}

	/** {@code fix} is what to change if the result is wrong. Null when there is nothing to fix. */
	public record Result(String test, Outcome outcome, String reason, String fix, Integer creditsExpected,
			List<Request> requests) {
	}

	public record Request(String reference, OffsetDateTime sentAt, int durationMs, Integer statusCode, String error,
			String responseSnippet) {
	}

	/** A run lives in this process, so one still open at startup was cut off. It is not resumed, because sending
	 * part of a duplicate test again would change the result. */
	@Override
	public void start() {
		interrupt(ATTACK_RUNS.STATUS.eq("RUNNING"));
	}

	@Override
	public void stop() {
	}

	@Override
	public boolean isRunning() {
		return false; // There is nothing to stop.
	}

	/** Before the web server, which starts last, so a new run cannot be mistaken for an old one. */
	@Override
	public int getPhase() {
		return 0;
	}

	UUID open(UUID userId, UUID endpointId, String request) {
		OffsetDateTime now = OffsetDateTime.now();
		var mine = ATTACK_RUNS.USER_ID.eq(userId);
		interrupt(mine.and(ATTACK_RUNS.STATUS.eq("RUNNING")).and(ATTACK_RUNS.STARTED_AT.lt(now.minus(ABANDONED))));
		if (this.db.fetchCount(ATTACK_RUNS, mine.and(ATTACK_RUNS.STARTED_AT.gt(now.minusDays(1)))) >= this.runsPerDay) {
			throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
					"The limit is " + this.runsPerDay + " runs in 24 hours");
		}
		UUID id = UUID.randomUUID();
		int inserted = this.db.insertInto(ATTACK_RUNS)
			.set(ATTACK_RUNS.ID, id)
			.set(ATTACK_RUNS.USER_ID, userId)
			.set(ATTACK_RUNS.ENDPOINT_ID, endpointId)
			.set(ATTACK_RUNS.REQUEST, JSONB.valueOf(request))
			.onConflictDoNothing() // The unique index allows one RUNNING row per user.
			.execute();
		if (inserted == 0) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "You already have a run in progress");
		}
		return id;
	}

	void save(UUID runId, int order, Result result) {
		this.transaction.executeWithoutResult(status -> {
			this.db.insertInto(ATTACK_RESULTS)
				.set(ATTACK_RESULTS.RUN_ID, runId)
				.set(ATTACK_RESULTS.TEST_ORDER, order)
				.set(ATTACK_RESULTS.TEST_NAME, result.test())
				.set(ATTACK_RESULTS.OUTCOME, result.outcome().name())
				.set(ATTACK_RESULTS.REASON, result.reason())
				.set(ATTACK_RESULTS.FIX, result.fix())
				.set(ATTACK_RESULTS.CREDITS_EXPECTED, result.creditsExpected())
				.execute();
			for (int i = 0; i < result.requests().size(); i++) {
				Request request = result.requests().get(i);
				this.db.insertInto(ATTACK_REQUESTS)
					.set(ATTACK_REQUESTS.RUN_ID, runId)
					.set(ATTACK_REQUESTS.TEST_ORDER, order)
					.set(ATTACK_REQUESTS.REQUEST_NUMBER, i + 1)
					.set(ATTACK_REQUESTS.REFERENCE, request.reference())
					.set(ATTACK_REQUESTS.SENT_AT, request.sentAt())
					.set(ATTACK_REQUESTS.DURATION_MS, request.durationMs())
					.set(ATTACK_REQUESTS.STATUS_CODE, request.statusCode())
					.set(ATTACK_REQUESTS.ERROR, request.error())
					.set(ATTACK_REQUESTS.RESPONSE_SNIPPET, request.responseSnippet())
					.execute();
			}
		});
	}

	/** {@code problem} is null when every test was done. */
	void close(UUID runId, String problem) {
		this.db.update(ATTACK_RUNS)
			.set(ATTACK_RUNS.STATUS, problem == null ? "FINISHED" : "STOPPED")
			.set(ATTACK_RUNS.PROBLEM, problem)
			.set(ATTACK_RUNS.FINISHED_AT, OffsetDateTime.now())
			.where(ATTACK_RUNS.ID.eq(runId))
			.and(ATTACK_RUNS.STATUS.eq("RUNNING"))
			.execute();
	}

	public Optional<Report> find(UUID userId, UUID runId) {
		return this.db.selectFrom(ATTACK_RUNS)
			.where(ATTACK_RUNS.ID.eq(runId))
			.and(ATTACK_RUNS.USER_ID.eq(userId))
			.fetchOptional(run -> new Report(run.getId(), run.getEndpointId(), run.getStatus(), run.getProblem(),
					run.getStartedAt(), run.getFinishedAt(), results(runId)));
	}

	/** Whether the server has said yes to this payment in an earlier run. */
	boolean alreadyAccepted(UUID endpointId, String reference) {
		return this.db.fetchExists(DSL.selectOne()
			.from(ATTACK_REQUESTS)
			.join(ATTACK_RUNS)
			.on(ATTACK_RUNS.ID.eq(ATTACK_REQUESTS.RUN_ID))
			.where(ATTACK_RUNS.ENDPOINT_ID.eq(endpointId))
			.and(ATTACK_REQUESTS.REFERENCE.eq(reference))
			.and(ATTACK_REQUESTS.STATUS_CODE.between(200, 299)));
	}

	Optional<String> lastRequest(UUID endpointId) {
		return this.db.select(ATTACK_RUNS.REQUEST)
			.from(ATTACK_RUNS)
			.where(ATTACK_RUNS.ENDPOINT_ID.eq(endpointId))
			.orderBy(ATTACK_RUNS.STARTED_AT.desc())
			.limit(1)
			.fetchOptional(row -> row.value1().data());
	}

	/** Callers make sure the endpoint is the user's own. */
	public List<Summary> newest(UUID endpointId) {
		return this.db
			.select(ATTACK_RUNS.ID, ATTACK_RUNS.STATUS, ATTACK_RUNS.PROBLEM, ATTACK_RUNS.STARTED_AT,
					ATTACK_RUNS.FINISHED_AT, count(Outcome.PASSED), count(Outcome.FAILED), count(Outcome.CHECK_YOURSELF),
					count(Outcome.SKIPPED))
			.from(ATTACK_RUNS)
			.leftJoin(ATTACK_RESULTS)
			.on(ATTACK_RESULTS.RUN_ID.eq(ATTACK_RUNS.ID))
			.where(ATTACK_RUNS.ENDPOINT_ID.eq(endpointId))
			.groupBy(ATTACK_RUNS.ID)
			.orderBy(ATTACK_RUNS.STARTED_AT.desc())
			.limit(LISTED)
			.fetchInto(Summary.class);
	}

	private static Field<Integer> count(Outcome outcome) {
		return DSL.count().filterWhere(ATTACK_RESULTS.OUTCOME.eq(outcome.name()));
	}

	private List<Result> results(UUID runId) {
		Map<Integer, List<Request>> requests = this.db.selectFrom(ATTACK_REQUESTS)
			.where(ATTACK_REQUESTS.RUN_ID.eq(runId))
			.orderBy(ATTACK_REQUESTS.REQUEST_NUMBER)
			.fetchGroups(ATTACK_REQUESTS.TEST_ORDER, r -> new Request(r.get(ATTACK_REQUESTS.REFERENCE),
					r.get(ATTACK_REQUESTS.SENT_AT), r.get(ATTACK_REQUESTS.DURATION_MS),
					r.get(ATTACK_REQUESTS.STATUS_CODE), r.get(ATTACK_REQUESTS.ERROR),
					r.get(ATTACK_REQUESTS.RESPONSE_SNIPPET)));
		return this.db.selectFrom(ATTACK_RESULTS)
			.where(ATTACK_RESULTS.RUN_ID.eq(runId))
			.orderBy(ATTACK_RESULTS.TEST_ORDER)
			.fetch(r -> new Result(r.getTestName(), Outcome.valueOf(r.getOutcome()), r.getReason(),
					r.getFix(), r.getCreditsExpected(), requests.getOrDefault(r.getTestOrder(), List.of())));
	}

	private void interrupt(Condition which) {
		this.db.update(ATTACK_RUNS)
			.set(ATTACK_RUNS.STATUS, "INTERRUPTED")
			.set(ATTACK_RUNS.PROBLEM, "The service restarted during this run. Start a new one")
			.set(ATTACK_RUNS.FINISHED_AT, OffsetDateTime.now())
			.where(which)
			.execute();
	}

}
