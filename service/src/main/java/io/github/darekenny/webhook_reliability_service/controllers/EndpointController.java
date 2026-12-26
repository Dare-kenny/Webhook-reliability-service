package io.github.darekenny.webhook_reliability_service.controllers;

import java.net.URI;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jooq.DSLContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;

@RestController
@RequestMapping("/api/endpoints")
class EndpointController {

	private final DSLContext db;

	private final SecureRandom random = new SecureRandom();

	EndpointController(DSLContext db) {
		this.db = db;
	}

	record NewEndpoint(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 2000) String targetUrl) {
	}

	record Endpoint(UUID id, String name, String ingestKey, String targetUrl, OffsetDateTime createdAt) {
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	Endpoint create(@Valid @RequestBody NewEndpoint request) {
		requireHttpUrl(request.targetUrl());
		byte[] key = new byte[24];
		this.random.nextBytes(key);
		return this.db.insertInto(ENDPOINTS)
			.set(ENDPOINTS.ID, UUID.randomUUID())
			.set(ENDPOINTS.NAME, request.name())
			.set(ENDPOINTS.INGEST_KEY, Base64.getUrlEncoder().withoutPadding().encodeToString(key))
			.set(ENDPOINTS.TARGET_URL, request.targetUrl())
			.returning()
			.fetchSingle()
			.into(Endpoint.class);
	}

	@GetMapping
	List<Endpoint> list() {
		return this.db.selectFrom(ENDPOINTS).orderBy(ENDPOINTS.CREATED_AT.desc()).limit(100).fetchInto(Endpoint.class);
	}

	private static void requireHttpUrl(String url) {
		try {
			URI uri = URI.create(url);
			boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
			if (http && uri.getHost() != null && uri.getUserInfo() == null) {
				return;
			}
		}
		catch (IllegalArgumentException ex) {
			// Falls through to the same 400.
		}
		throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "targetUrl must be a full http or https URL");
	}

}
