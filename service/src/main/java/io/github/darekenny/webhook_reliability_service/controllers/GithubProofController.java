package io.github.darekenny.webhook_reliability_service.controllers;

import java.io.Serializable;
import java.net.URI;
import java.util.Optional;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.account.RandomText;
import io.github.darekenny.webhook_reliability_service.ownership.GithubProof;
import io.github.darekenny.webhook_reliability_service.ownership.Ownership;
import io.github.darekenny.webhook_reliability_service.ownership.ProofMethod;
import jakarta.servlet.http.HttpSession;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;

/** The trip to GitHub and back that proves a server is the user's. It needs a browser: see SecurityConfig. */
@RestController
class GithubProofController {

	private static final Logger log = LoggerFactory.getLogger(GithubProofController.class);

	private static final String PENDING = "github-proof";

	private final DSLContext db;

	private final GithubProof github;

	private final Ownership ownership;

	GithubProofController(DSLContext db, GithubProof github, Ownership ownership) {
		this.db = db;
		this.github = github;
		this.ownership = ownership;
	}

	/** Kept in the session, so nobody can make another user's browser finish a trip it did not start. */
	record Pending(String state, UUID endpointId, boolean choseRepos) implements Serializable {
	}

	record Start(String url) {
	}

	@PostMapping("/api/endpoints/{id}/github-proof")
	Start start(@CurrentUser UUID userId, @PathVariable UUID id, HttpSession session) {
		URI target = target(userId, id)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such endpoint"));
		if (!this.ownership.options(target).contains(ProofMethod.GITHUB)) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "GitHub cannot prove this address");
		}
		return new Start(this.github.signInUrl(remember(session, id, false)));
	}

	@GetMapping("/github/callback")
	ResponseEntity<Void> finish(@CurrentUser UUID userId, HttpSession session,
			@RequestParam(required = false) String state, @RequestParam(required = false) String code,
			@RequestParam(name = "setup_action", required = false) String setupAction) {
		Pending pending = (Pending) session.getAttribute(PENDING);
		session.removeAttribute(PENDING);
		if (pending == null || !pending.state().equals(state)) {
			return redirect("/");
		}
		UUID id = pending.endpointId();
		Optional<URI> target = target(userId, id);
		if (target.isEmpty()) {
			return redirect("/");
		}
		if (code == null) {
			return back(id, "request".equals(setupAction) ? "waiting" : "stopped");
		}
		try {
			return switch (this.github.find(this.github.token(code), target.get().getHost())) {
				case PROVED -> {
					this.ownership.save(userId, id, ProofMethod.GITHUB);
					yield redirect("/servers/" + id + "/tests");
				}
				// The first time, GitHub has to ask which repos to share.
				case NO_REPOS_SHARED -> pending.choseRepos() ? back(id, "not-found")
						: redirect(this.github.chooseReposUrl() + "?state=" + remember(session, id, true));
				case NOT_FOUND -> back(id, "not-found");
			};
		}
		catch (RestClientException ex) {
			// Only the kind of error, because the message can hold part of GitHub's reply.
			log.warn("GitHub proof failed: {}", ex.getClass().getSimpleName());
			return back(id, "failed");
		}
	}

	private static String remember(HttpSession session, UUID id, boolean choseRepos) {
		String state = RandomText.ofBytes(24);
		session.setAttribute(PENDING, new Pending(state, id, choseRepos));
		return state;
	}

	private Optional<URI> target(UUID userId, UUID id) {
		return this.db.select(ENDPOINTS.TARGET_URL)
			.from(ENDPOINTS)
			.where(ENDPOINTS.ID.eq(id))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.fetchOptional(row -> URI.create(row.value1()));
	}

	/** The dashboard explains the reason. */
	private static ResponseEntity<Void> back(UUID id, String reason) {
		return redirect("/servers/" + id + "/tests?github=" + reason);
	}

	private static ResponseEntity<Void> redirect(String url) {
		return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(url)).build();
	}

}
