package io.github.darekenny.webhook_reliability_service.delivery;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.springframework.stereotype.Component;

/** Calls servers chosen by users. Every outcome, including a failure, comes back as a result. */
@Component
class SafeHttpClient {

	private static final int SNIPPET_BYTES = 1024;

	private final WebhookProperties.Delivery settings;

	private final TargetGuard guard;

	private final HttpClient http;

	SafeHttpClient(WebhookProperties properties, TargetGuard guard) {
		this.settings = properties.delivery();
		this.guard = guard;
		this.http = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(this.settings.connectTimeout())
			// A redirect could lead to a private address that the guard never saw.
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
	}

	DeliveryResult send(HttpRequest request) throws InterruptedException {
		CompletableFuture<HttpResponse<String>> call = null;
		try {
			this.guard.check(request.uri());
			call = this.http.sendAsync(request, info -> new SnippetSubscriber(SNIPPET_BYTES));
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
		catch (UnknownHostException | TargetGuard.BlockedTargetException ex) {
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
