package io.github.darekenny.webhook_reliability_service;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** The whole service over real HTTP, with a small server standing in for the developer's handler. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebhookFlowTests {

	private static final String INGEST = "test-ingest-token-0123456789";

	private static final String ADMIN = "test-admin-token-0123456789";

	record Received(Headers headers, byte[] body) {
	}

	private final List<Received> received = new CopyOnWriteArrayList<>();

	private final List<Integer> replies = new CopyOnWriteArrayList<>(); // Used in order, then 200.

	private volatile Duration handlerDelay = Duration.ZERO;

	private final HttpClient http = HttpClient.newHttpClient();

	@Autowired
	JsonMapper json;

	@Value("${local.server.port}")
	int port;

	private HttpServer handler;

	private String ingestKey;

	@BeforeEach
	void startHandler() throws Exception {
		this.handler = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		this.handler.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		this.handler.createContext("/hook", exchange -> {
			this.received.add(new Received(exchange.getRequestHeaders(), exchange.getRequestBody().readAllBytes()));
			int status = this.replies.isEmpty() ? 200 : this.replies.removeFirst();
			try {
				Thread.sleep(this.handlerDelay);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			byte[] reply = "x".repeat(5000).getBytes(UTF_8);
			exchange.sendResponseHeaders(status, reply.length);
			exchange.getResponseBody().write(reply);
			exchange.close();
		});
		this.handler.start();
		String target = "http://localhost:" + this.handler.getAddress().getPort() + "/hook";
		this.ingestKey = call("POST", "/api/endpoints", ADMIN, Map.of("name", "shop", "targetUrl", target), 201)
			.path("ingestKey")
			.stringValue();
	}

	@AfterEach
	void stopHandler() {
		this.handler.stop(0);
	}

	@Test
	void deliversTheExactBytesAndHeaders() throws Exception {
		byte[] body = "{ \"amount\" : 1.50,\n\"name\":\"Adé\" }".getBytes(UTF_8);
		UUID id = UUID.randomUUID();
		assertThat(ingest(id, this.ingestKey, body)).isEqualTo("STORED");

		JsonNode delivery = awaitStatus(id, 0, "SUCCEEDED");

		assertThat(this.received).singleElement().satisfies(request -> {
			assertThat(request.body()).isEqualTo(body);
			assertThat(request.headers().getFirst("x-paystack-signature")).isEqualTo("abc");
			assertThat(request.headers().getFirst("Webhook-Event-Id")).isEqualTo(id.toString());
			assertThat(request.headers().getFirst("Host")).startsWith("localhost");
		});
		assertThat(delivery.path("attempts").path(0).path("responseSnippet").stringValue()).hasSize(1024);
	}

	@Test
	void queueRedeliveryIsStoredAndDeliveredOnce() throws Exception {
		UUID id = UUID.randomUUID();
		assertThat(ingest(id, this.ingestKey, "{}".getBytes(UTF_8))).isEqualTo("STORED");
		assertThat(ingest(id, this.ingestKey, "{}".getBytes(UTF_8))).isEqualTo("DUPLICATE");

		awaitStatus(id, 0, "SUCCEEDED");
		assertThat(event(id).path("deliveries").size()).isEqualTo(1);
		assertThat(this.received).hasSize(1);
	}

	@Test
	void retriesUntilTheHandlerRecovers() throws Exception {
		this.replies.addAll(List.of(500, 302));
		UUID id = UUID.randomUUID();
		ingest(id, this.ingestKey, "{}".getBytes(UTF_8));

		JsonNode attempts = awaitStatus(id, 0, "SUCCEEDED").path("attempts");
		assertThat(attempts.valueStream().map(a -> a.path("statusCode").intValue())).containsExactly(500, 302, 200);
	}

	@Test
	void givesUpAfterTheLastAttemptAndCanBeReplayed() throws Exception {
		this.replies.addAll(List.of(500, 500, 500));
		UUID id = UUID.randomUUID();
		ingest(id, this.ingestKey, "{}".getBytes(UTF_8));
		assertThat(awaitStatus(id, 0, "DEAD").path("attempts").size()).isEqualTo(3);

		call("POST", "/api/events/" + id + "/replay", ADMIN, null, 202);

		awaitStatus(id, 1, "SUCCEEDED");
		assertThat(event(id).path("deliveries").path(0).path("status").stringValue()).isEqualTo("DEAD");
	}

	@Test
	void slowHandlerCountsAsAFailure() throws Exception {
		this.handlerDelay = Duration.ofMillis(1500);
		UUID id = UUID.randomUUID();
		ingest(id, this.ingestKey, "{}".getBytes(UTF_8));

		JsonNode delivery = awaitStatus(id, 0, "DEAD");
		assertThat(delivery.path("attempts").path(0).path("error").stringValue()).contains("No full reply");
	}

	@Test
	void doesNotStoreLiveDataOrUnknownKeys() throws Exception {
		UUID live = UUID.randomUUID();
		assertThat(ingest(live, this.ingestKey, "{\"data\":{\"domain\":\"live\"}}".getBytes(UTF_8)))
			.isEqualTo("LIVE_DATA_REJECTED");
		call("GET", "/api/events/" + live, ADMIN, null, 404);

		assertThat(ingest(UUID.randomUUID(), "nope", "{}".getBytes(UTF_8))).isEqualTo("UNKNOWN_KEY");
	}

	@Test
	void eachTokenOpensOnlyItsOwnPaths() throws Exception {
		call("GET", "/api/endpoints", null, null, 401);
		call("GET", "/api/endpoints", INGEST, null, 401);
		call("POST", "/internal/events", ADMIN, Map.of(), 401);
		call("GET", "/actuator/info", null, null, 401);
		call("GET", "/actuator/health/liveness", null, null, 200);
	}

	@Test
	void rejectsBadRequests() throws Exception {
		call("POST", "/api/endpoints", ADMIN, Map.of("name", "x", "targetUrl", "ftp://example.com"), 400);
		call("POST", "/internal/events", INGEST, Map.of("id", UUID.randomUUID()), 400);
	}

	private String ingest(UUID id, String key, byte[] body) throws Exception {
		return call("POST", "/internal/events", INGEST,
				Map.of("id", id, "ingestKey", key, "receivedAt", "2026-01-01T00:00:00Z", "headers",
						Map.of("content-type", "application/json", "x-paystack-signature", "abc", "host", "evil.test"),
						"body", body),
				200)
			.path("outcome")
			.stringValue();
	}

	private JsonNode event(UUID id) throws Exception {
		return call("GET", "/api/events/" + id, ADMIN, null, 200);
	}

	private JsonNode awaitStatus(UUID id, int delivery, String status) throws Exception {
		JsonNode current = null;
		for (int i = 0; i < 150; i++) {
			current = event(id).path("deliveries").path(delivery);
			if (current.path("status").asString("").equals(status)) {
				return current;
			}
			Thread.sleep(100);
		}
		throw new AssertionError("Expected " + status + " but the delivery is " + current);
	}

	private JsonNode call(String method, String path, String token, Object body, int expected) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://localhost:" + this.port + path))
			.header("Content-Type", "application/json")
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
					: HttpRequest.BodyPublishers.ofByteArray(this.json.writeValueAsBytes(body)));
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		var response = this.http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(method + " " + path + " " + response.body()).isEqualTo(expected);
		return response.body().isEmpty() ? this.json.nullNode() : this.json.readTree(response.body());
	}

}
