package io.github.darekenny.webhook_reliability_service.delivery;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Component;

/** Sends one webhook as the provider sent it. */
@Component
class DeliveryClient {

	/** These describe the original connection, not the webhook. HttpClient sets its own. */
	private static final Set<String> NOT_FORWARDED = Set.of("host", "content-length", "connection", "keep-alive",
			"transfer-encoding", "te", "trailer", "upgrade", "expect", "proxy-authorization", "proxy-connection",
			"accept-encoding");

	private final SafeHttpClient http;

	DeliveryClient(SafeHttpClient http) {
		this.http = http;
	}

	DeliveryResult send(DeliveryQueue.Job job) throws InterruptedException {
		HttpRequest.Builder request;
		try {
			request = HttpRequest.newBuilder(URI.create(job.targetUrl()))
				.POST(HttpRequest.BodyPublishers.ofByteArray(job.body()));
			job.headers().forEach((name, value) -> {
				if (!NOT_FORWARDED.contains(name.toLowerCase(Locale.ROOT))) {
					request.setHeader(name, value);
				}
			});
		}
		catch (IllegalArgumentException ex) {
			return DeliveryResult.failed("Cannot build the request: " + ex.getMessage());
		}
		request.setHeader("Webhook-Event-Id", job.eventId().toString());
		request.setHeader("Webhook-Attempt", String.valueOf(job.attemptNumber()));
		return this.http.send(request.build());
	}

}
