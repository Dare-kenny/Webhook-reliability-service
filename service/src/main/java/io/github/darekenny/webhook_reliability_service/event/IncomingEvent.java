package io.github.darekenny.webhook_reliability_service.event;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.constraints.NotNull;

/** One webhook as the Worker sends it. Jackson decodes the base64 body into the original bytes. */
public record IncomingEvent(@NotNull UUID id, @NotNull String ingestKey, @NotNull OffsetDateTime receivedAt,
		@NotNull Map<String, String> headers, @NotNull byte[] body) {
}
