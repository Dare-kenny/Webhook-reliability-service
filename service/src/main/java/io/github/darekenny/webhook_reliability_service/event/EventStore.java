package io.github.darekenny.webhook_reliability_service.event;

import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.delivery.DeliveryQueue;
import io.github.darekenny.webhook_reliability_service.monitoring.Metrics;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;

@Service
public class EventStore {

	public enum Outcome {

		STORED, DUPLICATE, UNKNOWN_KEY, LIVE_DATA_REJECTED

	}

	private static final Logger log = LoggerFactory.getLogger(EventStore.class);

	private final DSLContext db;

	private final TransactionTemplate transaction;

	private final DeliveryQueue queue;

	private final LiveDataCheck liveData;

	private final JsonMapper json;

	private final Metrics metrics;

	EventStore(DSLContext db, TransactionTemplate transaction, DeliveryQueue queue, LiveDataCheck liveData,
			JsonMapper json, Metrics metrics) {
		this.db = db;
		this.transaction = transaction;
		this.queue = queue;
		this.liveData = liveData;
		this.json = json;
		this.metrics = metrics;
		metrics.countReceived(Outcome.class);
	}

	public Outcome store(IncomingEvent event) {
		Outcome outcome = save(event);
		this.metrics.received(outcome);
		return outcome;
	}

	private Outcome save(IncomingEvent event) {
		if (this.liveData.looksLive(event.body())) {
			log.warn("Rejected event {}: it is marked as live-mode data", event.id());
			return Outcome.LIVE_DATA_REJECTED;
		}
		Outcome outcome = this.transaction.execute(status -> insert(event));
		if (outcome == Outcome.STORED) {
			// After commit, or the dispatcher could look before the row is visible.
			this.queue.signal();
		}
		return outcome;
	}

	/** The event and its delivery commit together, so neither exists without the other. An unverified endpoint's
	 * events are only kept, and can be replayed once the owner verifies it. */
	private Outcome insert(IncomingEvent event) {
		var endpoint = this.db.select(ENDPOINTS.ID, ENDPOINTS.VERIFIED_AT)
			.from(ENDPOINTS)
			.where(ENDPOINTS.INGEST_KEY.eq(event.ingestKey()))
			.fetchOne();
		if (endpoint == null) {
			return Outcome.UNKNOWN_KEY;
		}
		int inserted = this.db.insertInto(EVENTS)
			.set(EVENTS.ID, event.id())
			.set(EVENTS.ENDPOINT_ID, endpoint.value1())
			.set(EVENTS.HEADERS, JSONB.valueOf(this.json.writeValueAsString(event.headers())))
			.set(EVENTS.BODY, event.body())
			.set(EVENTS.RECEIVED_AT, event.receivedAt())
			.onConflict(EVENTS.ID)
			.doNothing()
			.execute();
		if (inserted == 0) {
			return Outcome.DUPLICATE;
		}
		if (endpoint.value2() != null) {
			this.queue.add(event.id());
		}
		return Outcome.STORED;
	}

}
