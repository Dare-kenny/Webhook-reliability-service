package io.github.darekenny.webhook_reliability_service.attack;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import io.github.darekenny.webhook_reliability_service.outbound.SafeHttpClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Asks the developer's server how many times a payment was credited. */
@Component
class CreditCheck {

	private final SafeHttpClient http;

	private final JsonMapper json;

	private final Duration wait;

	CreditCheck(SafeHttpClient http, JsonMapper json, WebhookProperties properties) {
		this.http = http;
		this.json = json;
		this.wait = properties.attacks().creditWait();
	}

	record Target(URI url, String secret) {
	}

	/** Either a number of credits, or a problem that says why there is none. */
	record Reading(Integer credits, String problem) {
	}

	/** A payment that was never sent must have no credits. This catches an endpoint that always says 1. */
	Optional<String> findProblem(Target target) {
		Reading reading = read(target, TestReference.next());
		if (reading.problem() != null) {
			return Optional.of(reading.problem());
		}
		return reading.credits() == 0 ? Optional.empty()
				: Optional.of("The check endpoint reported " + reading.credits()
						+ " credits for a payment that does not exist. It must answer 0");
	}

	/**
	 * Watches for the whole wait even when the number is already right, because a second credit can
	 * arrive late. Stops early only when there are too many, which cannot get better. The gaps double,
	 * so a test needs about five calls.
	 */
	Reading watch(Target target, String reference, int expected) throws InterruptedException {
		long end = System.nanoTime() + this.wait.toNanos();
		Duration gap = this.wait.dividedBy(20);
		while (true) {
			long left = end - System.nanoTime();
			Thread.sleep(Duration.ofNanos(Math.clamp(left, 0, gap.toNanos())));
			boolean last = left <= gap.toNanos();
			Reading reading = read(target, reference);
			if (last || (reading.credits() != null && reading.credits() > expected)) {
				return reading;
			}
			gap = gap.multipliedBy(2);
		}
	}

	private Reading read(Target target, String reference) {
		String timestamp = String.valueOf(Instant.now().getEpochSecond());
		byte[] signature = SignatureScheme.hmac(SignatureScheme.Algorithm.SHA256, target.secret(),
				(timestamp + "." + reference).getBytes(StandardCharsets.UTF_8));
		String separator = (target.url().getRawQuery() == null) ? "?" : "&";
		CallResult result = this.http.send("GET", URI.create(target.url() + separator + "reference=" + reference),
				Map.of("Accept", "application/json", "Webhook-Check-Signature",
						"t=" + timestamp + ",v1=" + HexFormat.of().formatHex(signature)),
				null);
		if (result.error() != null) {
			return new Reading(null, "The check endpoint did not answer: " + result.error());
		}
		if (result.statusCode() != 200) {
			return new Reading(null, "The check endpoint answered " + result.statusCode() + ", expected 200");
		}
		try {
			JsonNode body = this.json.readTree(result.responseSnippet());
			JsonNode credits = body.path("credits");
			if (reference.equals(body.path("reference").asString("")) && credits.isInt() && credits.intValue() >= 0) {
				return new Reading(credits.intValue(), null);
			}
		}
		catch (JacksonException ex) {
			// Falls through to the same message.
		}
		return new Reading(null,
				"The check endpoint must answer {\"reference\": \"<the one it was asked about>\", \"credits\": <number>}");
	}

}
