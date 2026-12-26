package io.github.darekenny.webhook_reliability_service.delivery;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import io.github.darekenny.webhook_reliability_service.TestcontainersConfiguration;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERY_ATTEMPTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;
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
		this.db.truncate(DELIVERY_ATTEMPTS, DELIVERIES, EVENTS, ENDPOINTS).execute();
		this.endpointId = UUID.randomUUID();
		this.db.insertInto(ENDPOINTS)
			.set(ENDPOINTS.ID, this.endpointId)
			.set(ENDPOINTS.NAME, "test")
			.set(ENDPOINTS.INGEST_KEY, "key")
			.set(ENDPOINTS.TARGET_URL, "http://localhost")
			.execute();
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

		this.queue.finish(slow, DeliveryResult.failed("late"));
		assertThat(status(id)).isEqualTo("DELIVERING");

		this.queue.finish(current, DeliveryResult.reply(200, "ok"));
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
				this.queue.claim(7).forEach(job -> mine.add(job.deliveryId()));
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

	private UUID newDelivery() {
		UUID eventId = UUID.randomUUID();
		this.db.insertInto(EVENTS)
			.set(EVENTS.ID, eventId)
			.set(EVENTS.ENDPOINT_ID, this.endpointId)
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
