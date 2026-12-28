package io.github.darekenny.webhook_reliability_service.delivery;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import io.github.darekenny.webhook_reliability_service.TestcontainersConfiguration;
import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.API_KEYS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERY_ATTEMPTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.USERS;
import static org.assertj.core.api.Assertions.assertThat;

/** Plays the part of workers by hand, so a crash can happen at an exact moment. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class DeliveryQueueTests {

	@MockitoBean
	Dispatcher dispatcher; // Replaced so that it does not claim the rows first.

	@Autowired
	DeliveryQueue queue;

	@Autowired
	DSLContext db;

	private UUID endpointId;

	@BeforeEach
	void emptyDatabase() {
		this.db.truncate(DELIVERY_ATTEMPTS, DELIVERIES, EVENTS, ENDPOINTS, API_KEYS, USERS).cascade().execute();
		this.endpointId = newEndpoint(1);
	}

	@Test
	void deliveryOfACrashedWorkerIsTakenOverOnceItsLeaseEnds() {
		UUID id = newDelivery();
		assertThat(this.queue.claim(10)).hasSize(1); // This worker now "crashes": it never calls finish.

		assertThat(this.queue.claim(10)).as("lease still running").isEmpty();
		endLease(id);
		List<DeliveryQueue.Job> takenOver = this.queue.claim(10);

		assertThat(takenOver).singleElement().satisfies(job -> {
			assertThat(job.deliveryId()).isEqualTo(id);
			assertThat(job.attemptNumber()).isEqualTo(2);
		});
		assertThat(this.db.fetchCount(DELIVERY_ATTEMPTS)).as("the cut-off attempt stays in the history").isEqualTo(2);
	}

	@Test
	void lateResultFromAnOldWorkerDoesNotOverrideTheNewOne() {
		UUID id = newDelivery();
		DeliveryQueue.Job slow = this.queue.claim(1).getFirst();
		endLease(id);
		DeliveryQueue.Job current = this.queue.claim(1).getFirst();

		this.queue.finish(slow, CallResult.failed("late"));
		assertThat(status(id)).isEqualTo("DELIVERING");

		this.queue.finish(current, CallResult.reply(200, "ok"));
		assertThat(status(id)).isEqualTo("SUCCEEDED");
	}

	@Test
	void crashOnTheLastAttemptEndsAsDead() {
		UUID id = newDelivery();
		for (int i = 0; i < 3; i++) {
			assertThat(this.queue.claim(1)).hasSize(1);
			endLease(id);
		}

		assertThat(this.queue.claim(1)).isEmpty();
		assertThat(status(id)).isEqualTo("DEAD");
	}

	@Test
	void workersClaimingTogetherNeverShareADelivery() throws Exception {
		for (int i = 0; i < 200; i++) {
			newDelivery();
		}
		Callable<List<UUID>> worker = () -> {
			List<UUID> mine = new ArrayList<>();
			// Empty can mean "all locked right now", so stop only when none are left to claim.
			while (this.db.fetchExists(DELIVERIES, DELIVERIES.STATUS.eq("PENDING"))) {
				for (DeliveryQueue.Job job : this.queue.claim(7)) {
					mine.add(job.deliveryId());
					this.queue.finish(job, CallResult.reply(200, "ok")); // Frees the user's share again.
				}
			}
			return mine;
		};
		List<UUID> claimed = new ArrayList<>();
		try (var pool = Executors.newFixedThreadPool(8)) {
			for (var result : pool.invokeAll(java.util.Collections.nCopies(8, worker))) {
				claimed.addAll(result.get());
			}
		}
		assertThat(claimed).hasSize(200).doesNotHaveDuplicates();
	}

	@Test
	void oneBusyUserLeavesRoomForOthers() {
		UUID busy = this.endpointId;
		for (int i = 0; i < 30; i++) {
			newDelivery(busy);
		}
		UUID other = newDelivery(newEndpoint(2)); // Last in line, behind 30 from the busy user.

		List<DeliveryQueue.Job> first = this.queue.claim(20);
		assertThat(first).hasSize(6).extracting(DeliveryQueue.Job::deliveryId).contains(other);
		assertThat(this.queue.claim(20)).as("the busy user's share is in use").isEmpty();

		var done = first.stream().filter(job -> !job.deliveryId().equals(other)).findFirst().orElseThrow();
		this.queue.finish(done, CallResult.reply(200, "ok"));
		assertThat(this.queue.claim(20)).hasSize(1);
	}

	private UUID newEndpoint(long githubId) {
		UUID userId = UUID.randomUUID();
		this.db.insertInto(USERS)
			.set(USERS.ID, userId)
			.set(USERS.GITHUB_ID, githubId)
			.set(USERS.GITHUB_LOGIN, "dev")
			.set(USERS.VERIFICATION_CODE, "code")
			.execute();
		UUID id = UUID.randomUUID();
		this.db.insertInto(ENDPOINTS)
			.set(ENDPOINTS.ID, id)
			.set(ENDPOINTS.USER_ID, userId)
			.set(ENDPOINTS.NAME, "test")
			.set(ENDPOINTS.INGEST_KEY, "key-" + githubId)
			.set(ENDPOINTS.TARGET_URL, "http://localhost")
			.execute();
		return id;
	}

	private UUID newDelivery() {
		return newDelivery(this.endpointId);
	}

	private UUID newDelivery(UUID endpointId) {
		UUID eventId = UUID.randomUUID();
		this.db.insertInto(EVENTS)
			.set(EVENTS.ID, eventId)
			.set(EVENTS.ENDPOINT_ID, endpointId)
			.set(EVENTS.HEADERS, JSONB.valueOf("{}"))
			.set(EVENTS.BODY, new byte[0])
			.set(EVENTS.RECEIVED_AT, OffsetDateTime.now())
			.execute();
		return this.queue.add(eventId);
	}

	private void endLease(UUID id) {
		this.db.update(DELIVERIES)
			.set(DELIVERIES.DUE_AT, OffsetDateTime.now().minusMinutes(1))
			.where(DELIVERIES.ID.eq(id))
			.execute();
	}

	private String status(UUID id) {
		return this.db.fetchValue(DELIVERIES.STATUS, DELIVERIES.ID.eq(id));
	}

}
