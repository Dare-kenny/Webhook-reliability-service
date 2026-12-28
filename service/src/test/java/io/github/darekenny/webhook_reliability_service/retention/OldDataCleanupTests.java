package io.github.darekenny.webhook_reliability_service.retention;

import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import io.github.darekenny.webhook_reliability_service.TestcontainersConfiguration;
import io.github.darekenny.webhook_reliability_service.account.Accounts;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.TableField;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_RESULTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_RUNS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;
import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OldDataCleanupTests {

	private static final OffsetDateTime OLD = OffsetDateTime.now().minusDays(OldDataCleanup.KEPT_DAYS).minusHours(1);

	private static final OffsetDateTime RECENT = OLD.plusHours(2);

	@Autowired
	OldDataCleanup cleanup;

	@Autowired
	Accounts accounts;

	@Autowired
	DSLContext db;

	private UUID userId;

	private UUID endpointId;

	@BeforeEach
	void newEndpoint() {
		this.userId = this.accounts.signIn(ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE), "dev");
		this.endpointId = UUID.randomUUID();
		this.db.insertInto(ENDPOINTS)
			.set(ENDPOINTS.ID, this.endpointId)
			.set(ENDPOINTS.USER_ID, this.userId)
			.set(ENDPOINTS.NAME, "test")
			.set(ENDPOINTS.INGEST_KEY, this.endpointId.toString())
			.set(ENDPOINTS.TARGET_URL, "http://localhost")
			.execute();
	}

	@Test
	void deletesOldEventsWithTheirDeliveriesAndKeepsRecentOnes() {
		UUID delivered = event(OLD, "SUCCEEDED");
		UUID failed = event(OLD, "DEAD");
		UUID neverSent = event(OLD, null);
		UUID recent = event(RECENT, "SUCCEEDED");

		this.cleanup.deleteOldData();

		assertThat(ids(EVENTS.ID, EVENTS.ENDPOINT_ID.eq(this.endpointId))).containsExactly(recent);
		assertThat(this.db.fetchCount(DELIVERIES, DELIVERIES.EVENT_ID.in(delivered, failed, neverSent))).isZero();
		assertThat(this.db.fetchCount(DELIVERIES, DELIVERIES.EVENT_ID.eq(recent))).isEqualTo(1);
		assertThat(this.db.fetchExists(ENDPOINTS, ENDPOINTS.ID.eq(this.endpointId))).isTrue();
	}

	@Test
	void anOldEventStillBeingDeliveredIsKept() {
		UUID waiting = event(OLD, "PENDING");
		UUID sending = event(OLD, "DELIVERING");

		this.cleanup.deleteOldData();

		assertThat(ids(EVENTS.ID, EVENTS.ENDPOINT_ID.eq(this.endpointId))).containsExactlyInAnyOrder(waiting, sending);
	}

	@Test
	void continuesUntilEveryGroupIsDone() {
		this.db.execute("""
				insert into events (id, endpoint_id, headers, body, received_at, stored_at)
				select gen_random_uuid(), ?, '{}', '', ?::timestamptz, ?::timestamptz from generate_series(1, ?)
				""", this.endpointId, OLD, OLD, 2 * OldDataCleanup.GROUP + 1);

		this.cleanup.deleteOldData();

		assertThat(this.db.fetchCount(EVENTS, EVENTS.ENDPOINT_ID.eq(this.endpointId))).isZero();
	}

	@Test
	void deletesOldReportsWithTheirResultsAndKeepsRecentOnes() {
		UUID old = run(OLD);
		UUID recent = run(RECENT);

		this.cleanup.deleteOldData();

		assertThat(ids(ATTACK_RUNS.ID, ATTACK_RUNS.USER_ID.eq(this.userId))).containsExactly(recent);
		assertThat(ids(ATTACK_RESULTS.RUN_ID, ATTACK_RESULTS.RUN_ID.in(old, recent))).containsExactly(recent);
	}

	private Set<UUID> ids(TableField<?, UUID> id, Condition condition) {
		return this.db.select(id).from(id.getTable()).where(condition).fetchSet(id);
	}

	private UUID event(OffsetDateTime storedAt, String deliveryStatus) {
		UUID id = UUID.randomUUID();
		this.db.insertInto(EVENTS)
			.set(EVENTS.ID, id)
			.set(EVENTS.ENDPOINT_ID, this.endpointId)
			.set(EVENTS.HEADERS, JSONB.valueOf("{}"))
			.set(EVENTS.BODY, new byte[0])
			.set(EVENTS.RECEIVED_AT, storedAt)
			.set(EVENTS.STORED_AT, storedAt)
			.execute();
		if (deliveryStatus != null) {
			this.db.insertInto(DELIVERIES)
				.set(DELIVERIES.ID, UUID.randomUUID())
				.set(DELIVERIES.EVENT_ID, id)
				.set(DELIVERIES.STATUS, deliveryStatus)
				.set(DELIVERIES.DUE_AT, OffsetDateTime.now().plusHours(1)) // So the dispatcher leaves it alone.
				.execute();
		}
		return id;
	}

	private UUID run(OffsetDateTime startedAt) {
		UUID id = UUID.randomUUID();
		this.db.insertInto(ATTACK_RUNS)
			.set(ATTACK_RUNS.ID, id)
			.set(ATTACK_RUNS.USER_ID, this.userId)
			.set(ATTACK_RUNS.ENDPOINT_ID, this.endpointId)
			.set(ATTACK_RUNS.REQUEST, JSONB.valueOf("{}"))
			.set(ATTACK_RUNS.STATUS, "FINISHED")
			.set(ATTACK_RUNS.STARTED_AT, startedAt)
			.execute();
		this.db.insertInto(ATTACK_RESULTS)
			.set(ATTACK_RESULTS.RUN_ID, id)
			.set(ATTACK_RESULTS.TEST_ORDER, 1)
			.set(ATTACK_RESULTS.TEST_NAME, "NORMAL")
			.set(ATTACK_RESULTS.OUTCOME, "PASSED")
			.set(ATTACK_RESULTS.REASON, "test")
			.execute();
		return id;
	}

}
