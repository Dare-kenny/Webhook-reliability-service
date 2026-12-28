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
import java.util.concurrent.ThreadLocalRandom;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.github.darekenny.webhook_reliability_service.account.Accounts;
import io.github.darekenny.webhook_reliability_service.account.ApiKeys;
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

	private String apiKey;

	private String endpointId;

	private volatile String published = "";

	@Autowired
	Accounts accounts;

	@Autowired
	ApiKeys keys;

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
		this.handler.createContext("/.well-known/webhook-reliability.txt", exchange -> {
			byte[] text = this.published.getBytes(UTF_8);
			exchange.sendResponseHeaders(200, text.length == 0 ? -1 : text.length);
			exchange.getResponseBody().write(text);
			exchange.close();
		});
		this.handler.start();
		this.apiKey = newUser();
		String target = "http://localhost:" + this.handler.getAddress().getPort() + "/hook";
		JsonNode endpoint = call("POST", "/api/endpoints", this.apiKey, Map.of("name", "shop", "targetUrl", target), 201);
		this.ingestKey = endpoint.path("ingestKey").stringValue();
		this.endpointId = endpoint.path("id").stringValue();
		this.published = "someone-else\n" + code(this.apiKey) + "\n";
		call("POST", "/api/endpoints/" + this.endpointId + "/verify", this.apiKey, null, 200);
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
			assertThat(request.headers().getFirst("x-provider-signature")).isEqualTo("abc");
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

		call("POST", "/api/events/" + id + "/replay", this.apiKey, null, 202);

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
		call("GET", "/api/events/" + live, this.apiKey, null, 404);

		assertThat(ingest(UUID.randomUUID(), "nope", "{}".getBytes(UTF_8))).isEqualTo("UNKNOWN_KEY");
	}

	@Test
	void eachTokenOpensOnlyItsOwnPaths() throws Exception {
		call("GET", "/api/endpoints", null, null, 401);
		call("GET", "/api/endpoints", INGEST, null, 401);
		call("POST", "/internal/events", null, Map.of(), 401);
		call("POST", "/internal/events", this.apiKey, Map.of(), 401);
		call("GET", "/actuator/info", null, null, 401);
		call("GET", "/actuator/prometheus", null, null, 401);
		call("GET", "/livez", null, null, 200);
	}

	@Test
	void rejectsBadRequests() throws Exception {
		call("POST", "/api/endpoints", this.apiKey, Map.of("name", "x", "targetUrl", "ftp://example.com"), 400);
		call("POST", "/internal/events", INGEST, Map.of("id", UUID.randomUUID()), 400);
	}

	@Test
	void listsEventsInPagesWithoutGapsOrRepeats() throws Exception {
		String target = "http://localhost:" + this.handler.getAddress().getPort() + "/hook";
		JsonNode unverified = call("POST", "/api/endpoints", this.apiKey, Map.of("name", "b", "targetUrl", target), 201);
		List<String> sent = new java.util.ArrayList<>();
		for (int i = 0; i < 52; i++) { // All with the same time, so only the id can separate the pages.
			UUID id = UUID.randomUUID();
			ingest(id, unverified.path("ingestKey").stringValue(), "{}".getBytes(UTF_8));
			sent.add(id.toString());
		}
		String list = "/api/events?endpointId=" + unverified.path("id").stringValue();
		List<String> first = ids(call("GET", list, this.apiKey, null, 200));
		List<String> second = ids(call("GET", list + "&before=" + first.getLast(), this.apiKey, null, 200));
		assertThat(first).hasSize(50);
		assertThat(second).hasSize(2);
		assertThat(java.util.stream.Stream.concat(first.stream(), second.stream())).containsExactlyInAnyOrderElementsOf(sent);
		assertThat(call("GET", list, this.apiKey, null, 200).path(0).path("status").isNull()).as("never sent").isTrue();
	}

	@Test
	void theListShowsTheNewestDelivery() throws Exception {
		this.replies.addAll(List.of(500, 500, 500));
		UUID id = UUID.randomUUID();
		ingest(id, this.ingestKey, "{}".getBytes(UTF_8));
		awaitStatus(id, 0, "DEAD");
		String list = "/api/events?endpointId=" + this.endpointId;
		JsonNode event = call("GET", list, this.apiKey, null, 200).path(0);
		assertThat(event.path("status").stringValue()).isEqualTo("DEAD");
		assertThat(event.path("attemptCount").intValue()).isEqualTo(3);

		call("POST", "/api/events/" + id + "/replay", this.apiKey, null, 202);
		awaitStatus(id, 1, "SUCCEEDED");
		JsonNode events = call("GET", list, this.apiKey, null, 200);
		assertThat(events.size()).as("a replay is not a second event").isEqualTo(1);
		assertThat(events.path(0).path("status").stringValue()).isEqualTo("SUCCEEDED");
	}

	@Test
	void showsContentExactlyAsItArrived() throws Exception {
		String text = "{ \"name\":\"Adé\",\n\"html\":\"<script>\" }";
		UUID id = UUID.randomUUID();
		ingest(id, this.ingestKey, text.getBytes(UTF_8));
		JsonNode content = call("GET", "/api/events/" + id + "/content", this.apiKey, null, 200);
		assertThat(content.path("body").stringValue()).isEqualTo(text);
		assertThat(content.path("base64").booleanValue()).isFalse();
		assertThat(content.path("headers").path("x-provider-signature").stringValue()).isEqualTo("abc");

		byte[] notText = { (byte) 0xff, 0, (byte) 0xfe };
		UUID binary = UUID.randomUUID();
		ingest(binary, this.ingestKey, notText);
		content = call("GET", "/api/events/" + binary + "/content", this.apiKey, null, 200);
		assertThat(content.path("base64").booleanValue()).isTrue();
		assertThat(java.util.Base64.getDecoder().decode(content.path("body").stringValue())).isEqualTo(notText);
	}

	@Test
	void renamesAndDeletesAnEndpointWithEverythingInIt() throws Exception {
		String endpoint = "/api/endpoints/" + this.endpointId;
		JsonNode renamed = call("PATCH", endpoint, this.apiKey, Map.of("name", "new name"), 200);
		assertThat(renamed.path("name").stringValue()).isEqualTo("new name");
		assertThat(renamed.path("ingestKey").stringValue()).isEqualTo(this.ingestKey);
		call("PATCH", endpoint, this.apiKey, Map.of("name", " "), 400);

		UUID id = UUID.randomUUID();
		ingest(id, this.ingestKey, "{}".getBytes(UTF_8));
		awaitStatus(id, 0, "SUCCEEDED");
		call("DELETE", endpoint, this.apiKey, null, 204);
		call("DELETE", endpoint, this.apiKey, null, 404);
		call("GET", "/api/events/" + id, this.apiKey, null, 404);
		assertThat(ingest(UUID.randomUUID(), this.ingestKey, "{}".getBytes(UTF_8))).isEqualTo("UNKNOWN_KEY");
	}

	@Test
	void usersCannotSeeOrTouchEachOthersData() throws Exception {
		UUID id = UUID.randomUUID();
		ingest(id, this.ingestKey, "{}".getBytes(UTF_8));
		awaitStatus(id, 0, "SUCCEEDED");
		String eve = newUser();

		assertThat(call("GET", "/api/endpoints", eve, null, 200).size()).isZero();
		assertThat(call("GET", "/api/events?endpointId=" + this.endpointId, eve, null, 200).size()).isZero();
		call("GET", "/api/events/" + id, eve, null, 404);
		call("POST", "/api/events/" + id + "/replay", eve, null, 404);
		call("GET", "/api/events/" + id + "/content", eve, null, 404);
		call("POST", "/api/endpoints/" + this.endpointId + "/verify", eve, null, 404);
		call("PATCH", "/api/endpoints/" + this.endpointId, eve, Map.of("name", "mine"), 404);
		call("DELETE", "/api/endpoints/" + this.endpointId, eve, null, 404);

		assertThat(call("GET", "/api/events?endpointId=" + this.endpointId, this.apiKey, null, 200).size()).isEqualTo(1);
		assertThat(this.received).hasSize(1);
	}

	@Test
	void sendsNothingUntilTheOwnerProvesControl() throws Exception {
		String target = "http://localhost:" + this.handler.getAddress().getPort() + "/hook";
		String eve = newUser(); // The server publishes the first user's code, not this one's.
		JsonNode endpoint = call("POST", "/api/endpoints", eve, Map.of("name", "victim", "targetUrl", target), 201);
		String verify = "/api/endpoints/" + endpoint.path("id").stringValue() + "/verify";
		assertThat(call("POST", verify, eve, null, 422).path("detail").stringValue()).contains("code is not in");

		UUID id = UUID.randomUUID();
		assertThat(ingest(id, endpoint.path("ingestKey").stringValue(), "{}".getBytes(UTF_8))).isEqualTo("STORED");
		assertThat(call("GET", "/api/events/" + id, eve, null, 200).path("deliveries").size()).isZero();
		call("POST", "/api/events/" + id + "/replay", eve, null, 409);
		assertThat(this.received).isEmpty();

		this.published = code(eve);
		call("POST", verify, eve, null, 200);
		call("POST", "/api/events/" + id + "/replay", eve, null, 202);
		for (int i = 0; i < 100 && this.received.isEmpty(); i++) {
			Thread.sleep(50);
		}
		assertThat(this.received).hasSize(1);
	}

	private String newUser() {
		UUID id = this.accounts.signIn(ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE), "dev");
		return this.keys.create(id, "test").key();
	}

	private String code(String key) throws Exception {
		return call("GET", "/api/me", key, null, 200).path("verificationCode").stringValue();
	}

	private String ingest(UUID id, String key, byte[] body) throws Exception {
		return call("POST", "/internal/events", INGEST,
				Map.of("id", id, "ingestKey", key, "receivedAt", "2026-01-01T00:00:00Z", "headers",
						Map.of("content-type", "application/json", "x-provider-signature", "abc", "host", "evil.test"),
						"body", body),
				200)
			.path("outcome")
			.stringValue();
	}

	private static List<String> ids(JsonNode events) {
		return events.valueStream().map(event -> event.path("id").stringValue()).toList();
	}

	private JsonNode event(UUID id) throws Exception {
		return call("GET", "/api/events/" + id, this.apiKey, null, 200);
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
