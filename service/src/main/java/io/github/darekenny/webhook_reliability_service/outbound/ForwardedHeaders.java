package io.github.darekenny.webhook_reliability_service.outbound;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The headers of a received webhook that make sense to send on. */
public final class ForwardedHeaders {

	/** These describe the original connection, not the webhook. The HTTP client sets its own. */
	private static final Set<String> CONNECTION_ONLY = Set.of("host", "content-length", "connection", "keep-alive",
			"transfer-encoding", "te", "trailer", "upgrade", "expect", "proxy-authorization", "proxy-connection",
			"accept-encoding");

	private ForwardedHeaders() {
	}

	/** Header names ignore case in the returned map, as they do in HTTP. */
	public static Map<String, String> of(Map<String, String> received) {
		Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		headers.putAll(received);
		// Not keySet().removeAll(...), which can compare names by the Set's case-sensitive rule.
		CONNECTION_ONLY.forEach(headers::remove);
		return headers;
	}

	public static boolean isConnectionOnly(String name) {
		return CONNECTION_ONLY.contains(name.toLowerCase(Locale.ROOT));
	}

}
