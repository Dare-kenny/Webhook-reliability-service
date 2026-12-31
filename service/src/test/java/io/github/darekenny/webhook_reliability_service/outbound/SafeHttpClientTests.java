package io.github.darekenny.webhook_reliability_service.outbound;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SafeHttpClientTests {

	private final AtomicInteger calls = new AtomicInteger();

	private HttpServer server;

	@BeforeEach
	void start() throws Exception {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", exchange -> {
			this.calls.incrementAndGet();
			exchange.sendResponseHeaders(200, 0);
			for (int i = 0; exchange.getRequestURI().getPath().equals("/slow") && i < 40; i++) {
				exchange.getResponseBody().write('x');
				exchange.getResponseBody().flush();
				try {
					Thread.sleep(100);
				}
				catch (InterruptedException ex) {
					return;
				}
			}
			exchange.close();
		});
		this.server.start();
	}

	@AfterEach
	void stop() {
		this.server.stop(0);
	}

	@Test
	void connectsToTheAddressThatWasChecked() {
		AtomicInteger lookUps = new AtomicInteger();
		TargetGuard guard = new TargetGuard(settings(true)) {
			@Override
			InetAddress[] lookUp(String host) {
				lookUps.incrementAndGet();
				return new InetAddress[] { InetAddress.getLoopbackAddress() };
			}
		};
		// Only the guard knows this name, so a second lookup anywhere else would fail.
		CallResult result = new SafeHttpClient(settings(true), guard).send("GET", url("only-in-guard.invalid", "/"),
				Map.of(), null);
		assertThat(result.statusCode()).as(result.toString()).isEqualTo(200);
		assertThat(lookUps).hasValue(1);
	}

	@Test
	void neverConnectsToPrivateAddresses() {
		SafeHttpClient client = new SafeHttpClient(settings(false), new TargetGuard(settings(false)));
		for (String host : new String[] { "127.0.0.1", "localhost", "[::1]", "2130706433" }) {
			assertThat(client.send("GET", url(host, "/"), Map.of(), null).statusCode()).as(host).isNull();
		}
		assertThat(client.send("GET", url("127.0.0.1", "/"), Map.of(), null).error()).contains("private");
		assertThat(this.calls).hasValue(0);
	}

	@Test
	void stopsAReplyThatTricklesIn() {
		SafeHttpClient client = new SafeHttpClient(settings(true), new TargetGuard(settings(true)));
		long start = System.nanoTime();
		CallResult result = client.send("GET", url("127.0.0.1", "/slow"), Map.of(), null);
		assertThat(result.error()).contains("No full reply");
		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
	}

	private URI url(String host, String path) {
		return URI.create("http://" + host + ":" + this.server.getAddress().getPort() + path);
	}

	private static WebhookProperties settings(boolean allowPrivate) {
		Duration second = Duration.ofSeconds(1);
		return new WebhookProperties("x".repeat(16), "unused", "unused", "unused", null,
				new WebhookProperties.Attacks(second, 1), new WebhookProperties.Delivery(1, 1, 1, second, second, second,
				second, second.multipliedBy(2), second, allowPrivate));
	}

}
