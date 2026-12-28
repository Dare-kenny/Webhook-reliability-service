package io.github.darekenny.webhook_reliability_service.delivery;

import java.net.URI;

import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import io.github.darekenny.webhook_reliability_service.outbound.ForwardedHeaders;
import io.github.darekenny.webhook_reliability_service.outbound.SafeHttpClient;
import org.springframework.stereotype.Component;

/** Sends one webhook as the provider sent it. */
@Component
class DeliveryClient {

	private final SafeHttpClient http;

	DeliveryClient(SafeHttpClient http) {
		this.http = http;
	}

	CallResult send(DeliveryQueue.Job job) {
		var headers = ForwardedHeaders.of(job.headers());
		headers.put("Webhook-Event-Id", job.eventId().toString());
		headers.put("Webhook-Attempt", String.valueOf(job.attemptNumber()));
		return this.http.send("POST", URI.create(job.targetUrl()), headers, job.body());
	}

}
