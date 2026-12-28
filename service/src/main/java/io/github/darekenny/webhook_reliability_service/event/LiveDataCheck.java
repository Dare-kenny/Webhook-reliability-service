package io.github.darekenny.webhook_reliability_service.event;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Best-effort guard for the test-mode-only rule. It catches payloads that say they are live, with
 * {@code domain = "live"} or {@code livemode = true}. Providers that do not mark the mode in the
 * payload cannot be caught this way.
 */
@Component
public class LiveDataCheck {

	private final JsonMapper json;

	LiveDataCheck(JsonMapper json) {
		this.json = json;
	}

	public boolean looksLive(byte[] body) {
		try {
			JsonNode root = this.json.readTree(body);
			return isLive(root) || isLive(root.path("data"));
		}
		catch (JacksonException ex) {
			return false; // Not JSON, so there is no marker to read.
		}
	}

	private static boolean isLive(JsonNode node) {
		JsonNode domain = node.path("domain");
		JsonNode livemode = node.path("livemode");
		return (domain.isString() && domain.stringValue().equalsIgnoreCase("live"))
				|| (livemode.isBoolean() && livemode.booleanValue());
	}

}
