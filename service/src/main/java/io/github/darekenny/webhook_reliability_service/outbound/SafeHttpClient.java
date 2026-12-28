package io.github.darekenny.webhook_reliability_service.outbound;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

/**
 * Calls servers chosen by users. Every outcome, including a failure, comes back as a result.
 *
 * <p>Apache's client is used because it lets TargetGuard do the DNS lookup. The address that was
 * checked is then the address that is connected to. With the JDK client those are two lookups, and a
 * hostile DNS server could answer them differently.
 */
@Component
public class SafeHttpClient {

	private static final int SNIPPET_BYTES = 1024;

	private final Duration timeout;

	private final CloseableHttpClient http;

	private final ScheduledExecutorService deadlines = Executors
		.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("http-deadlines").factory());

	SafeHttpClient(WebhookProperties properties, TargetGuard guard) {
		this.timeout = properties.delivery().requestTimeout();
		var connections = PoolingHttpClientConnectionManagerBuilder.create()
			.setDnsResolver(guard)
			.setDefaultConnectionConfig(ConnectionConfig.custom()
				.setConnectTimeout(Timeout.of(properties.delivery().connectTimeout()))
				.setSocketTimeout(Timeout.of(this.timeout))
				.build())
			// The dispatcher and the attack limits decide how much runs at once, not this pool.
			.setMaxConnTotal(1000)
			.setMaxConnPerRoute(1000)
			.build();
		this.http = HttpClients.custom()
			.setConnectionManager(connections)
			.setDefaultRequestConfig(RequestConfig.custom().setProtocolUpgradeEnabled(false).build())
			.setConnectionReuseStrategy((request, response, context) -> false)
			// Each of these would send something the caller did not ask for.
			.disableRedirectHandling()
			.disableAutomaticRetries()
			.disableCookieManagement()
			.disableContentCompression()
			.disableDefaultUserAgent()
			.build();
	}

	/** {@code body} may be null. */
	public CallResult send(String method, URI uri, Map<String, String> headers, byte[] body) {
		HttpUriRequestBase request = new HttpUriRequestBase(method, uri);
		headers.forEach(request::setHeader);
		request.setHeader("Connection", "close");
		if (body != null) {
			request.setEntity(new ByteArrayEntity(body, null));
		}
		// Socket timeouts restart with every byte. This also stops a reply that trickles in forever.
		AtomicBoolean late = new AtomicBoolean();
		ScheduledFuture<?> deadline = this.deadlines.schedule(() -> {
			late.set(true);
			request.cancel();
		}, this.timeout.toMillis(), TimeUnit.MILLISECONDS);
		try (var response = this.http.executeOpen(null, request, null)) {
			InputStream content = (response.getEntity() == null) ? null : response.getEntity().getContent();
			// Closing the response hangs up, so the rest of a huge reply is never read.
			byte[] start = (content == null) ? new byte[0] : content.readNBytes(SNIPPET_BYTES);
			// Postgres text cannot hold a NUL character, so one in a reply would make the save fail.
			return CallResult.reply(response.getCode(), new String(start, StandardCharsets.UTF_8).replace("\0", ""));
		}
		catch (IOException ex) {
			return CallResult.failed(
					late.get() ? "No full reply within " + this.timeout.toSeconds() + "s" : describe(ex));
		}
		finally {
			deadline.cancel(false);
		}
	}

	private static String describe(IOException error) {
		return switch (error) {
			case TargetGuard.BlockedTargetException ex -> ex.getMessage();
			case UnknownHostException ex -> "Host name not found";
			case ConnectException ex -> "Could not connect";
			case ConnectTimeoutException ex -> "Could not connect";
			default -> error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage());
		};
	}

	@PreDestroy
	void close() throws IOException {
		this.deadlines.shutdownNow();
		this.http.close();
	}

}
