package io.github.darekenny.webhook_reliability_service.controllers;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.event.IngestKeys;
import io.github.darekenny.webhook_reliability_service.ownership.Ownership;
import io.github.darekenny.webhook_reliability_service.ownership.ProofMethod;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SelectField;
import org.jooq.impl.DSL;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_RUNS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.CHECK_SETTINGS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.SIGNATURE_SETTINGS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.USERS;

@RestController
@RequestMapping("/api/endpoints")
class EndpointController {

	private static final int MAX_ENDPOINTS = 20;

	/** In the order of the Saved record. Leaves out user_id. */
	private static final List<SelectField<?>> COLUMNS = List.of(ENDPOINTS.ID, ENDPOINTS.NAME, ENDPOINTS.INGEST_KEY,
			ENDPOINTS.TARGET_URL, ENDPOINTS.VERIFIED_AT, ENDPOINTS.CREATED_AT,
			DSL.field(DSL.exists(DSL.selectOne()
				.from(SIGNATURE_SETTINGS)
				.where(SIGNATURE_SETTINGS.ENDPOINT_ID.eq(ENDPOINTS.ID)))),
			DSL.field(DSL.exists(DSL.selectOne()
				.from(CHECK_SETTINGS)
				.where(CHECK_SETTINGS.ENDPOINT_ID.eq(ENDPOINTS.ID)))), ENDPOINTS.PROOF_METHOD);

	private final DSLContext db;

	private final Ownership ownership;

	private final IngestKeys ingestKeys;

	EndpointController(DSLContext db, Ownership ownership, IngestKeys ingestKeys) {
		this.db = db;
		this.ownership = ownership;
		this.ingestKeys = ingestKeys;
	}

	record NewEndpoint(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 2000) String targetUrl) {
	}

	record NewName(@NotBlank @Size(max = 100) String name) {
	}

	private record Saved(UUID id, String name, String ingestKey, String targetUrl, OffsetDateTime verifiedAt,
			OffsetDateTime createdAt, boolean signatureSaved, boolean checkSaved, String proofMethod) {
	}

	/** The two "saved" fields say which parts of the attack test setup are done. {@code proofs} are the ways to
	 * verify it, easiest first, and {@code proofRanOut} means that tests need a new one. */
	record Endpoint(UUID id, String name, String ingestKey, String targetUrl, OffsetDateTime verifiedAt,
			OffsetDateTime createdAt, boolean signatureSaved, boolean checkSaved, List<ProofMethod> proofs,
			boolean proofRanOut) {
	}

	private Endpoint view(Record row) {
		Saved one = row.into(Saved.class);
		return new Endpoint(one.id(), one.name(), one.ingestKey(), one.targetUrl(), one.verifiedAt(), one.createdAt(),
				one.signatureSaved(), one.checkSaved(), this.ownership.options(URI.create(one.targetUrl())),
				Ownership.ranOut(ProofMethod.valueOf(one.proofMethod()), one.verifiedAt()));
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	Endpoint create(@CurrentUser UUID userId, @Valid @RequestBody NewEndpoint request) {
		requireHttpUrl(request.targetUrl());
		if (this.db.fetchCount(ENDPOINTS, ENDPOINTS.USER_ID.eq(userId)) >= MAX_ENDPOINTS) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "The limit is " + MAX_ENDPOINTS + " endpoints");
		}
		return this.db.insertInto(ENDPOINTS)
			.set(ENDPOINTS.ID, UUID.randomUUID())
			.set(ENDPOINTS.USER_ID, userId)
			.set(ENDPOINTS.NAME, request.name())
			.set(ENDPOINTS.INGEST_KEY, this.ingestKeys.create())
			.set(ENDPOINTS.TARGET_URL, request.targetUrl())
			.returningResult(COLUMNS)
			.fetchSingle(this::view);
	}

	@GetMapping
	List<Endpoint> list(@CurrentUser UUID userId) {
		return this.db.select(COLUMNS)
			.from(ENDPOINTS)
			.where(ENDPOINTS.USER_ID.eq(userId))
			.orderBy(ENDPOINTS.CREATED_AT.desc())
			.fetch(this::view);
	}

	/** Only the name. A new address would need new proof of ownership, so that is a new endpoint. */
	@PatchMapping("/{id}")
	Endpoint rename(@CurrentUser UUID userId, @PathVariable UUID id, @Valid @RequestBody NewName request) {
		return this.db.update(ENDPOINTS)
			.set(ENDPOINTS.NAME, request.name())
			.where(ENDPOINTS.ID.eq(id))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.returningResult(COLUMNS)
			.fetchOptional(this::view)
			.orElseThrow(EndpointController::notFound);
	}

	/** The database removes the endpoint's events, settings and reports with it. */
	@DeleteMapping("/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void delete(@CurrentUser UUID userId, @PathVariable UUID id) {
		var mine = ENDPOINTS.ID.eq(id).and(ENDPOINTS.USER_ID.eq(userId));
		int deleted = this.db.deleteFrom(ENDPOINTS)
			.where(mine)
			.andNotExists(DSL.selectOne()
				.from(ATTACK_RUNS)
				.where(ATTACK_RUNS.ENDPOINT_ID.eq(ENDPOINTS.ID))
				.and(ATTACK_RUNS.STATUS.eq("RUNNING")))
			.execute();
		if (deleted == 0) {
			throw this.db.fetchExists(ENDPOINTS, mine)
					? new ResponseStatusException(HttpStatus.CONFLICT, "Wait for the test run to finish first")
					: notFound();
		}
	}

	/** No transaction is open while the user's server is called. */
	@PostMapping("/{id}/verify")
	Endpoint verify(@CurrentUser UUID userId, @PathVariable UUID id,
			@RequestParam(defaultValue = "FILE") ProofMethod method) {
		if (method == ProofMethod.GITHUB) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use the dashboard to prove it with GitHub");
		}
		var mine = ENDPOINTS.ID.eq(id).and(ENDPOINTS.USER_ID.eq(userId));
		var target = this.db.select(ENDPOINTS.TARGET_URL, USERS.VERIFICATION_CODE)
			.from(ENDPOINTS)
			.join(USERS)
			.on(USERS.ID.eq(ENDPOINTS.USER_ID))
			.where(mine)
			.fetchOptional()
			.orElseThrow(EndpointController::notFound);
		Optional<String> problem = this.ownership.findProblem(method, URI.create(target.value1()), target.value2());
		if (problem.isPresent()) {
			throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, problem.get());
		}
		this.ownership.save(userId, id, method);
		return this.db.select(COLUMNS).from(ENDPOINTS).where(mine).fetchOptional(this::view)
			.orElseThrow(EndpointController::notFound);
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND, "No such endpoint");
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
