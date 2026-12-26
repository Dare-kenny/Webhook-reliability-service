package io.github.darekenny.webhook_reliability_service.delivery;

import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.springframework.stereotype.Component;

/** Sends one webhook. Every outcome, including a failure, comes back as a result. */
@Component
class DeliveryClient {

	private static final int SNIPPET_BYTES = 1024;

	/** These describe the original connection, not the webhook. HttpClient sets its own. */
	private static final Set<String> NOT_FORWARDED = Set.of("host", "content-length", "connection", "keep-alive",
			"transfer-encoding", "te", "trailer", "upgrade", "expect", "proxy-authorization", "proxy-connection",
			"accept-encoding");

	private final WebhookProperties.Delivery settings;

	private final TargetGuard guard;

	private final HttpClient http;

	DeliveryClient(WebhookProperties properties, TargetGuard guard) {
		this.settings = properties.delivery();
		this.guard = guard;
		this.http = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(this.settings.connectTimeout())
			// A redirect could lead to a private address that the guard never saw.
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
	}

	DeliveryResult send(DeliveryQueue.Job job) throws InterruptedException {
		CompletableFuture<HttpResponse<String>> call = null;
		try {
			URI target = URI.create(job.targetUrl());
			this.guard.check(target);
			HttpRequest.Builder request = HttpRequest.newBuilder(target)
				.POST(HttpRequest.BodyPublishers.ofByteArray(job.body()));
			job.headers().forEach((name, value) -> {
				if (!NOT_FORWARDED.contains(name.toLowerCase(Locale.ROOT))) {
					request.setHeader(name, value);
				}
			});
			request.setHeader("Webhook-Event-Id", job.eventId().toString());
			request.setHeader("Webhook-Attempt", String.valueOf(job.attemptNumber()));

			call = this.http.sendAsync(request.build(), info -> new SnippetSubscriber(SNIPPET_BYTES));
			// HttpRequest.timeout stops at the headers. This also covers a body that trickles in forever.
			HttpResponse<String> response = call.get(this.settings.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
			return DeliveryResult.reply(response.statusCode(), response.body());
		}
		catch (TimeoutException ex) {
			call.cancel(true);
			return DeliveryResult.failed("No full reply within " + this.settings.requestTimeout().toSeconds() + "s");
		}
		catch (ExecutionException ex) {
			return DeliveryResult.failed(describe(ex.getCause()));
		}
		catch (UnknownHostException | TargetGuard.BlockedTargetException | IllegalArgumentException ex) {
			return DeliveryResult.failed(describe(ex));
		}
	}

	private static String describe(Throwable error) {
		return switch (error) {
			case UnknownHostException ex -> "Host name not found";
			case ConnectException ex -> "Could not connect";
			default -> error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage());
		};
	}

}
