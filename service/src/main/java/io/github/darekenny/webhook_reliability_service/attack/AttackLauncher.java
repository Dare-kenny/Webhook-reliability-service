package io.github.darekenny.webhook_reliability_service.attack;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.event.LiveDataCheck;
import io.github.darekenny.webhook_reliability_service.ownership.Ownership;
import io.github.darekenny.webhook_reliability_service.ownership.ProofMethod;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.jooq.DSLContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.USERS;

/** Checks a request for a run, and starts it in the background. */
@Service
public class AttackLauncher {

	private final DSLContext db;

	private final AttackSettings settings;

	private final AttackRuns runs;

	private final AttackRunner runner;

	private final LiveDataCheck liveData;

	private final JsonMapper json;

	AttackLauncher(DSLContext db, AttackSettings settings, AttackRuns runs, AttackRunner runner,
			LiveDataCheck liveData, JsonMapper json) {
		this.db = db;
		this.settings = settings;
		this.runs = runs;
		this.runner = runner;
		this.liveData = liveData;
		this.json = json;
	}

	/** Either the id of a webhook the service caught, or one pasted in. */
	public record Source(UUID eventId, Map<String, String> headers, @Size(max = 200_000) String body) {
	}

	/** {@code uniquePaths} are other ids to renew for each test, and {@code earlierEvent} should have come first.
	 * {@code keepReference} sends the real payment, for servers that ask the provider about each one. */
	public record NewRun(Boolean testServer, @NotNull @Valid Source event, @NotNull String referencePath,
			@Size(max = 10) List<@NotNull String> uniquePaths, String amountPath, String datePath,
			@Valid Source earlierEvent, @Min(0) @Max(10) Integer creditsAfterBoth, Boolean keepReference) {
	}

	public UUID start(UUID userId, UUID endpointId, NewRun request) {
		if (!Boolean.TRUE.equals(request.testServer())) {
			throw badRequest("Set testServer to true to confirm that this is a test server. "
					+ "The tests create fake payments");
		}
		var endpoint = this.db.select(ENDPOINTS.TARGET_URL, ENDPOINTS.VERIFIED_AT, USERS.VERIFICATION_CODE,
				ENDPOINTS.PROOF_METHOD)
			.from(ENDPOINTS)
			.join(USERS)
			.on(USERS.ID.eq(ENDPOINTS.USER_ID))
			.where(ENDPOINTS.ID.eq(endpointId))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptional()
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such endpoint"));
		if (endpoint.value2() == null) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Verify the endpoint before testing it");
		}
		ProofMethod proof = ProofMethod.valueOf(endpoint.value4());
		if (Ownership.ranOut(proof, endpoint.value2())) {
			throw new ResponseStatusException(HttpStatus.CONFLICT,
					"The proof from GitHub lasts 30 days. Prove that the server is yours again");
		}
		var signing = this.settings.signing(endpointId)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
					"Save the test secret before running the tests"));
		var fields = SampleWebhook.Fields.of(request.referencePath(), request.uniquePaths(), request.amountPath(),
				request.datePath());
		SampleWebhook event = load(userId, request.event(), fields);
		SampleWebhook earlier = (request.earlierEvent() == null) ? null : load(userId, request.earlierEvent(), fields);
		int creditsAfterBoth = (request.creditsAfterBoth() == null) ? 1 : request.creditsAfterBoth();

		boolean keepReference = Boolean.TRUE.equals(request.keepReference());
		if (keepReference && this.runs.alreadyAccepted(endpointId, event.reference())) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Your server already accepted this payment in an "
					+ "earlier run, so it should ignore it now. Make a new test payment, then paste that webhook");
		}

		UUID runId = this.runs.open(userId, endpointId, this.json.writeValueAsString(request));
		var job = new AttackRunner.Job(runId, URI.create(endpoint.value1()), proof, endpoint.value3(), signing, event,
				earlier, creditsAfterBoth, keepReference);
		Thread.ofVirtual().name("attack-" + runId).start(() -> this.runner.run(job));
		return runId;
	}

	/** Callers make sure the endpoint is the user's own. */
	public Optional<NewRun> lastRequest(UUID endpointId) {
		return this.runs.lastRequest(endpointId).map(request -> this.json.readValue(request, NewRun.class));
	}

	private SampleWebhook load(UUID userId, Source source, SampleWebhook.Fields fields) {
		if ((source.eventId() == null) == (source.body() == null)) {
			throw badRequest("Give either an eventId or a pasted body");
		}
		if (source.eventId() == null) {
			byte[] body = source.body().getBytes(StandardCharsets.UTF_8);
			if (this.liveData.looksLive(body)) {
				throw badRequest("This webhook is marked as live. Use test-mode data only");
			}
			return SampleWebhook.of(this.json, source.headers() == null ? Map.of() : source.headers(), body, fields);
		}
		var event = this.db.select(EVENTS.HEADERS, EVENTS.BODY)
			.from(EVENTS)
			.join(ENDPOINTS)
			.on(ENDPOINTS.ID.eq(EVENTS.ENDPOINT_ID))
			.where(EVENTS.ID.eq(source.eventId()))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptional()
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such event"));
		Map<String, String> headers = this.json.readValue(event.value1().data(), new TypeReference<>() {
		});
		return SampleWebhook.of(this.json, headers, event.value2(), fields);
	}

	private static ResponseStatusException badRequest(String message) {
		return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
	}

}
