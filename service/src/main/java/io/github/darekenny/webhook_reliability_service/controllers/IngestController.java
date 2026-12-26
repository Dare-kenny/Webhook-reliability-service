package io.github.darekenny.webhook_reliability_service.controllers;

import io.github.darekenny.webhook_reliability_service.event.EventStore;
import io.github.darekenny.webhook_reliability_service.event.IncomingEvent;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Called by the Cloudflare Worker's queue consumer, once per event. */
@RestController
class IngestController {

	private final EventStore events;

	IngestController(EventStore events) {
		this.events = events;
	}

	record IngestResponse(EventStore.Outcome outcome) {
	}

	/**
	 * Any 2xx tells the Worker to drop the event from the queue, so it is only sent once the event is
	 * committed or can never be accepted. Everything else makes the queue try again.
	 */
	@PostMapping("/internal/events")
	IngestResponse ingest(@Valid @RequestBody IncomingEvent event) {
		return new IngestResponse(this.events.store(event));
	}

}
