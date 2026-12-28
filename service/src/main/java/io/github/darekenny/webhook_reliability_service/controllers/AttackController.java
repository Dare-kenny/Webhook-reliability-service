package io.github.darekenny.webhook_reliability_service.controllers;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.attack.AttackLauncher;
import io.github.darekenny.webhook_reliability_service.attack.AttackRuns;
import io.github.darekenny.webhook_reliability_service.attack.AttackSettings;
import io.github.darekenny.webhook_reliability_service.attack.SignaturePresets;
import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.jooq.DSLContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;

/** Attack tests: how an endpoint is signed and checked, then runs and their reports. */
@RestController
@RequestMapping("/api")
class AttackController {

	private final DSLContext db;

	private final AttackSettings settings;

	private final AttackLauncher launcher;

	private final AttackRuns runs;

	AttackController(DSLContext db, AttackSettings settings, AttackLauncher launcher, AttackRuns runs) {
		this.db = db;
		this.settings = settings;
		this.launcher = launcher;
		this.runs = runs;
	}

	/** Leave out {@code secret} to have one made, or to keep the one already saved. */
	record NewSignature(@NotNull SignatureScheme.Method method, String header, String timestampHeader,
			SignatureScheme.Algorithm algorithm, SignatureScheme.Encoding encoding, String signedText,
			String headerValue, String secret, Boolean generateSecret) {
	}

	record NewCheck(@NotBlank @Size(max = 2000) String url, Boolean generateSecret) {
	}

	record StartedRun(UUID id) {
	}

	/**
	 * Each part is null until it has been saved. The secrets are left out. {@code lastRequest} is what the
	 * newest run was started with, so that the same tests can be run again after a fix.
	 */
	record TestSetup(SignatureScheme signature, String checkUrl, AttackLauncher.NewRun lastRequest) {
	}

	@GetMapping("/signature-presets")
	List<SignaturePresets.Preset> presets() {
		return SignaturePresets.ALL;
	}

	@GetMapping("/endpoints/{id}/test-setup")
	TestSetup testSetup(@CurrentUser UUID userId, @PathVariable UUID id) {
		endpoint(userId, id);
		return new TestSetup(this.settings.savedScheme(id).orElse(null), this.settings.savedCheckUrl(id).orElse(null),
				this.launcher.lastRequest(id).orElse(null));
	}

	@PutMapping("/endpoints/{id}/signature")
	AttackSettings.SavedSignature saveSignature(@CurrentUser UUID userId, @PathVariable UUID id,
			@Valid @RequestBody NewSignature request) {
		endpoint(userId, id);
		var scheme = new SignatureScheme(request.method(), request.header(), request.timestampHeader(),
				request.algorithm(), request.encoding(), request.signedText(), request.headerValue());
		return this.settings.saveSignature(id, scheme, request.secret(), Boolean.TRUE.equals(request.generateSecret()));
	}

	@PutMapping("/endpoints/{id}/check")
	AttackSettings.SavedCheck saveCheck(@CurrentUser UUID userId, @PathVariable UUID id,
			@Valid @RequestBody NewCheck request) {
		Endpoint endpoint = endpoint(userId, id);
		if (!endpoint.verified()) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Verify the endpoint before adding a check");
		}
		return this.settings.saveCheck(id, endpoint.target(), request.url(),
				Boolean.TRUE.equals(request.generateSecret()));
	}

	@PostMapping("/endpoints/{id}/attack-runs")
	@ResponseStatus(HttpStatus.ACCEPTED)
	StartedRun start(@CurrentUser UUID userId, @PathVariable UUID id,
			@Valid @RequestBody AttackLauncher.NewRun request) {
		return new StartedRun(this.launcher.start(userId, id, request));
	}

	@GetMapping("/endpoints/{id}/attack-runs")
	List<AttackRuns.Summary> runs(@CurrentUser UUID userId, @PathVariable UUID id) {
		endpoint(userId, id);
		return this.runs.newest(id);
	}

	@GetMapping("/attack-runs/{id}")
	AttackRuns.Report report(@CurrentUser UUID userId, @PathVariable UUID id) {
		return this.runs.find(userId, id)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such run"));
	}

	private record Endpoint(URI target, boolean verified) {
	}

	private Endpoint endpoint(UUID userId, UUID id) {
		return this.db.select(ENDPOINTS.TARGET_URL, ENDPOINTS.VERIFIED_AT)
			.from(ENDPOINTS)
			.where(ENDPOINTS.ID.eq(id))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptional(row -> new Endpoint(URI.create(row.value1()), row.value2() != null))
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such endpoint"));
	}

}
