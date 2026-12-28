package io.github.darekenny.webhook_reliability_service.controllers;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.delivery.DeliveryQueue;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERY_ATTEMPTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;

/** Someone else's event gets the same 404 as one that does not exist, so ids cannot be probed. */
@RestController
@RequestMapping("/api/events")
class EventController {

	private static final int PAGE = 50;

	private final DSLContext db;

	private final DeliveryQueue queue;

	private final JsonMapper json;

	EventController(DSLContext db, DeliveryQueue queue, JsonMapper json) {
		this.db = db;
		this.queue = queue;
		this.json = json;
	}

	/** Describes the newest delivery. Both are null when the event was kept but never sent. */
	record EventSummary(UUID id, UUID endpointId, OffsetDateTime receivedAt, String status, Integer attemptCount) {
	}

	/** {@code body} is the text itself, or base64 when the bytes are not valid text. */
	record Content(Map<String, String> headers, String body, boolean base64) {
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

	/**
	 * Newest first, one page at a time. {@code before} is the last id of the page already shown, so
	 * events that arrive in the meantime cannot shift the next page.
	 */
	@GetMapping
	List<EventSummary> list(@CurrentUser UUID userId, @RequestParam UUID endpointId,
			@RequestParam(required = false) UUID before) {
		var newest = DSL.select(DELIVERIES.STATUS, DELIVERIES.ATTEMPT_COUNT)
			.from(DELIVERIES)
			.where(DELIVERIES.EVENT_ID.eq(EVENTS.ID))
			.orderBy(DELIVERIES.CREATED_AT.desc())
			.limit(1)
			.asTable("newest");
		var older = (before == null) ? DSL.noCondition()
				: DSL.row(EVENTS.RECEIVED_AT, EVENTS.ID)
					.lt(DSL.select(EVENTS.as("last").RECEIVED_AT, EVENTS.as("last").ID)
						.from(EVENTS.as("last"))
						.where(EVENTS.as("last").ID.eq(before))
						.and(EVENTS.as("last").ENDPOINT_ID.eq(endpointId)));
		return this.db
			.select(EVENTS.ID, EVENTS.ENDPOINT_ID, EVENTS.RECEIVED_AT, newest.field(DELIVERIES.STATUS),
					newest.field(DELIVERIES.ATTEMPT_COUNT))
			.from(EVENTS)
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.leftJoin(DSL.lateral(newest))
			.on(DSL.trueCondition())
			.where(EVENTS.ENDPOINT_ID.eq(endpointId))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.and(older)
			.orderBy(EVENTS.RECEIVED_AT.desc(), EVENTS.ID.desc())
			.limit(PAGE)
			.fetchInto(EventSummary.class);
	}

	@GetMapping("/{id}")
	EventDetail get(@CurrentUser UUID userId, @PathVariable UUID id) {
		var event = this.db.select(EVENTS.ENDPOINT_ID, EVENTS.RECEIVED_AT)
			.from(EVENTS)
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(EVENTS.ID.eq(id))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptional()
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
		return new EventDetail(id, event.value1(), event.value2(), deliveries);
	}

	/** Apart from the history, which is read again and again while a delivery is in progress. */
	@GetMapping("/{id}/content")
	Content content(@CurrentUser UUID userId, @PathVariable UUID id) {
		var event = this.db.select(EVENTS.HEADERS, EVENTS.BODY)
			.from(EVENTS)
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(EVENTS.ID.eq(id))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptional()
			.orElseThrow(EventController::notFound);
		Map<String, String> headers = this.json.readValue(event.value1().data(), new TypeReference<>() {
		});
		byte[] body = event.value2();
		try {
			// Unlike new String(bytes), this fails on bytes that are not text instead of replacing them.
			String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
			return new Content(headers, text, false);
		}
		catch (CharacterCodingException ex) {
			return new Content(headers, Base64.getEncoder().encodeToString(body), true);
		}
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
