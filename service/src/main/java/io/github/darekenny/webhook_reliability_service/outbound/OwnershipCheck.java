package io.github.darekenny.webhook_reliability_service.outbound;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * Checks that a user controls a server, by looking for their code at a fixed path on it. The path is
 * at the root, so someone who only controls one page on a shared host cannot pass.
 */
@Component
public class OwnershipCheck {

	public static final String PATH = "/.well-known/webhook-reliability.txt";

	private final SafeHttpClient http;

	OwnershipCheck(SafeHttpClient http) {
		this.http = http;
	}

	/** Empty when the code was found. Otherwise says what went wrong, for the user to read. */
	public Optional<String> findProblem(URI target, String code) {
		URI file = URI.create(target.getScheme() + "://" + target.getRawAuthority() + PATH);
		CallResult result = this.http.send("GET", file, Map.of(), null);
		if (result.error() != null) {
			return Optional.of("Could not read " + file + ": " + result.error());
		}
		if (result.statusCode() != 200) {
			return Optional.of(file + " answered " + result.statusCode() + ", expected 200");
		}
		// One code per line, so that teammates can share a server.
		boolean found = result.responseSnippet().lines().map(String::strip).anyMatch(code::equals);
		return found ? Optional.empty() : Optional.of("Your verification code is not in " + file);
	}

}
