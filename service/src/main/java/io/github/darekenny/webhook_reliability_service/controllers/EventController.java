package io.github.darekenny.webhook_reliability_service.controllers;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.delivery.DeliveryQueue;
import org.jooq.DSLContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERY_ATTEMPTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;

/** Someone else's event gets the same 404 as one that does not exist, so ids cannot be probed. */
@RestController
@RequestMapping("/api/events")
class EventController {

	private final DSLContext db;

	private final DeliveryQueue queue;

	EventController(DSLContext db, DeliveryQueue queue) {
		this.db = db;
		this.queue = queue;
	}

	record EventSummary(UUID id, UUID endpointId, OffsetDateTime receivedAt) {
	}

	record EventDetail(UUID id, UUID endpointId, OffsetDateTime receivedAt, List<Delivery> deliveries) {
	}

	record Delivery(UUID id, String status, OffsetDateTime dueAt, OffsetDateTime createdAt, OffsetDateTime finishedAt,
			List<Attempt> attempts) {
	}

	record Attempt(int attemptNumber, OffsetDateTime startedAt, OffsetDateTime finishedAt, Integer statusCode,
			String error, String responseSnippet) {
	}

	record Replay(UUID deliveryId) {
	}

	@GetMapping
	List<EventSummary> list(@CurrentUser UUID userId, @RequestParam UUID endpointId) {
		return this.db.select(EVENTS.ID, EVENTS.ENDPOINT_ID, EVENTS.RECEIVED_AT)
			.from(EVENTS)
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(EVENTS.ENDPOINT_ID.eq(endpointId))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.orderBy(EVENTS.RECEIVED_AT.desc())
			.limit(100)
			.fetchInto(EventSummary.class);
	}

	@GetMapping("/{id}")
	EventDetail get(@CurrentUser UUID userId, @PathVariable UUID id) {
		EventSummary event = this.db.select(EVENTS.ID, EVENTS.ENDPOINT_ID, EVENTS.RECEIVED_AT)
			.from(EVENTS)
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(EVENTS.ID.eq(id))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptionalInto(EventSummary.class)
			.orElseThrow(EventController::notFound);
		Map<UUID, List<Attempt>> attempts = this.db.select(DELIVERY_ATTEMPTS.fields())
			.from(DELIVERY_ATTEMPTS)
			.join(DELIVERIES)
			.on(DELIVERIES.ID.eq(DELIVERY_ATTEMPTS.DELIVERY_ID))
			.where(DELIVERIES.EVENT_ID.eq(id))
			.orderBy(DELIVERY_ATTEMPTS.ATTEMPT_NUMBER)
			.fetchGroups(DELIVERY_ATTEMPTS.DELIVERY_ID,
					r -> new Attempt(r.get(DELIVERY_ATTEMPTS.ATTEMPT_NUMBER), r.get(DELIVERY_ATTEMPTS.STARTED_AT),
							r.get(DELIVERY_ATTEMPTS.FINISHED_AT), r.get(DELIVERY_ATTEMPTS.STATUS_CODE),
							r.get(DELIVERY_ATTEMPTS.ERROR), r.get(DELIVERY_ATTEMPTS.RESPONSE_SNIPPET)));
		List<Delivery> deliveries = this.db.selectFrom(DELIVERIES)
			.where(DELIVERIES.EVENT_ID.eq(id))
			.orderBy(DELIVERIES.CREATED_AT)
			.fetch(d -> new Delivery(d.getId(), d.getStatus(), d.getDueAt(), d.getCreatedAt(), d.getFinishedAt(),
					attempts.getOrDefault(d.getId(), List.of())));
		return new EventDetail(event.id(), event.endpointId(), event.receivedAt(), deliveries);
	}

	@PostMapping("/{id}/replay")
	@ResponseStatus(HttpStatus.ACCEPTED)
	Replay replay(@CurrentUser UUID userId, @PathVariable UUID id) {
		var endpoint = this.db.select(ENDPOINTS.VERIFIED_AT)
			.from(EVENTS)
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(EVENTS.ID.eq(id))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptional()
			.orElseThrow(EventController::notFound);
		if (endpoint.value1() == null) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Verify the endpoint before sending events to it");
		}
		UUID deliveryId = this.queue.add(id);
		this.queue.signal();
		return new Replay(deliveryId);
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND, "No such event");
	}

}
