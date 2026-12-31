package io.github.darekenny.webhook_reliability_service.controllers;

import java.util.List;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.account.ApiKeys;
import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import io.github.darekenny.webhook_reliability_service.outbound.OwnershipCheck;
import io.github.darekenny.webhook_reliability_service.ownership.DnsProof;
import io.github.darekenny.webhook_reliability_service.ownership.GithubProof;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jooq.DSLContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.USERS;

/** The caller's own account. The /keys paths need a browser sign-in: see SecurityConfig. */
@RestController
@RequestMapping("/api")
class AccountController {

	private static final int MAX_KEYS = 10;

	private final DSLContext db;

	private final ApiKeys keys;

	private final GithubProof github;

	private final String receiveUrl;

	AccountController(DSLContext db, ApiKeys keys, GithubProof github, WebhookProperties properties) {
		this.db = db;
		this.keys = keys;
		this.github = github;
		this.receiveUrl = properties.receiveUrl();
	}

	/** Webhooks go to {@code receiveUrl}, then {@code /in/} and the endpoint's ingest key.
	 * {@code chooseReposUrl} is null without a GitHub App. */
	record Me(String login, String verificationCode, String verificationPath, String verificationDnsPrefix,
			String chooseReposUrl, String receiveUrl) {
	}

	record NewKey(@NotBlank @Size(max = 100) String name) {
	}

	@GetMapping("/me")
	Me me(@CurrentUser UUID userId) {
		return this.db.select(USERS.GITHUB_LOGIN, USERS.VERIFICATION_CODE)
			.from(USERS)
			.where(USERS.ID.eq(userId))
			.fetchSingle(r -> new Me(r.value1(), r.value2(), OwnershipCheck.PATH, DnsProof.PREFIX,
					this.github.ready() ? this.github.chooseReposUrl() : null, this.receiveUrl));
	}

	@GetMapping("/keys")
	List<ApiKeys.ApiKey> keys(@CurrentUser UUID userId) {
		return this.keys.active(userId);
	}

	@PostMapping("/keys")
	@ResponseStatus(HttpStatus.CREATED)
	ApiKeys.NewApiKey createKey(@CurrentUser UUID userId, @Valid @RequestBody NewKey request) {
		if (this.keys.active(userId).size() >= MAX_KEYS) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Revoke a key first: the limit is " + MAX_KEYS);
		}
		return this.keys.create(userId, request.name());
	}

	@DeleteMapping("/keys/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void revokeKey(@CurrentUser UUID userId, @PathVariable UUID id) {
		if (!this.keys.revoke(userId, id)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such key");
		}
	}

}
