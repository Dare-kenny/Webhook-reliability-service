package io.github.darekenny.webhook_reliability_service.attack;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import io.github.darekenny.webhook_reliability_service.TestcontainersConfiguration;
import io.github.darekenny.webhook_reliability_service.account.Accounts;
import io.github.darekenny.webhook_reliability_service.account.ApiKeys;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_RUNS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.SIGNATURE_SETTINGS;
import static org.assertj.core.api.Assertions.assertThat;

/** Runs the attacks on a real handler. The correct one must fail nothing, and every bug must show. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AttackTests {

	private static final String PAID = """
			{"event":"payment.success","data":{"id":12345,"reference":"order_1","amount":500000,"paid_at":"2025-06-01T10:00:00.000Z"}}""";

	private static final String PENDING = PAID.replace("payment.success", "payment.pending");

	private static final Map<String, Object> SCHEME = Map.of("method", "HMAC", "header", "x-provider-signature",
			"algorithm", "SHA256", "encoding", "HEX", "signedText", "{timestamp}.{body}", "headerValue",
			"t={timestamp},v1={signature}");

	private final HttpClient http = HttpClient.newHttpClient();

	@Autowired
	JsonMapper json;

	@Autowired
	DSLContext db;

	@Autowired
	Accounts accounts;

	@Autowired
	ApiKeys keys;

	@Autowired
	AttackRuns runs;

	@Value("${local.server.port}")
	int port;

	private Shop shop;

	private UUID userId;

	private String key;

	private String endpoint;

	@BeforeEach
	void openShop() throws Exception {
		this.shop = new Shop();
		this.userId = newUser();
		this.key = this.keys.create(this.userId, "test").key();
		this.endpoint = "/api/endpoints/" + call("POST", "/api/endpoints", this.key,
				Map.of("name", "shop", "targetUrl", this.shop.url("/hook")), 201)
			.path("id")
			.stringValue();
	}

	@AfterEach
	void closeShop() {
		this.shop.close();
	}

	private static final List<String> TO_LOOK_UP = List.of("NORMAL", "DUPLICATE_IN_TURN", "DUPLICATE_AT_ONCE", "LATE",
			"WRONG_ORDER");

	private static final List<String> FORGED = List.of("FORGED_WRONG_SECRET", "FORGED_NO_SIGNATURE",
			"FORGED_CHANGED_BODY");

	/** How often the shop credited the payment that each result says to look up. */
	private Map<String, Integer> credited(JsonNode report) {
		return report.path("results").valueStream().collect(Collectors.toMap(r -> r.path("test").stringValue(), r -> {
			String reference = r.path("requests").path(0).path("reference").stringValue();
			if (r.path("outcome").stringValue().equals("CHECK_YOURSELF")) {
				assertThat(r.path("reason").stringValue()).contains("Look up " + reference);
			}
			return this.shop.credited(reference);
		}));
	}

	@Test
	void correctHandlerFailsNothing() throws Exception {
		setUp();
		JsonNode report = attack(request());
		assertThat(outcomes(report)).as(report.toString()).hasSize(8);
		TO_LOOK_UP.forEach(test -> assertThat(outcomes(report)).containsEntry(test, "CHECK_YOURSELF"));
		FORGED.forEach(test -> assertThat(outcomes(report)).containsEntry(test, "PASSED"));
		TO_LOOK_UP.forEach(test -> assertThat(credited(report)).containsEntry(test, 1));
		assertThat(report.path("status").stringValue()).isEqualTo("FINISHED");
		assertThat(report.path("results").path(2).path("requests").size()).isEqualTo(5);

		// Copies are identical, and different tests never share an id.
		var ids = this.shop.received.stream()
			.collect(Collectors.groupingBy(event -> event.at("/data/reference").stringValue(),
					Collectors.mapping(event -> event.at("/data/id").longValue(), Collectors.toSet())));
		assertThat(ids).hasSize(5).doesNotContainKey("order_1");
		assertThat(ids.values().stream().filter(set -> set.size() == 1)).as("all but the wrong-order test").hasSize(4);
	}

	/** The tests must bring each bug out, so that the developer sees it when they look the payment up. */
	@ParameterizedTest
	@CsvSource({ "NO_MEMORY, DUPLICATE_IN_TURN, 2", "NO_MEMORY, DUPLICATE_AT_ONCE, 5",
			"LOOKS_UP_THEN_CREDITS, DUPLICATE_AT_ONCE, 5", "PENDING_UNDOES_PAYMENT, WRONG_ORDER, 0",
			"NO_SIGNATURE_CHECK, FORGED_WRONG_SECRET, 1", "NO_SIGNATURE_CHECK, FORGED_CHANGED_BODY, 1",
			"ACCEPTS_MISSING_SIGNATURE, FORGED_NO_SIGNATURE, 1" })
	void eachBugShowsInThePaymentToLookUp(Shop.Bug bug, String test, int credits) throws Exception {
		setUp();
		this.shop.bugs.add(bug);
		JsonNode report = attack(request());
		assertThat(outcomes(report)).as(report.toString()).containsEntry(test, "CHECK_YOURSELF");
		assertThat(credited(report)).containsEntry(test, credits);
	}

	@Test
	void findsTheProviderWithoutBeingTold() throws Exception {
		verify();
		this.shop.secret = "my-own-test-secret";
		call("PUT", this.endpoint + "/signature", this.key, Map.of("method", "KNOWN", "secret", this.shop.secret), 200);
		for (var preset : SignaturePresets.ALL) {
			this.shop.provider = preset.settings();
			var outcomes = outcomes(attack(request()));
			assertThat(outcomes).as(preset.name())
				.containsEntry("NORMAL", "CHECK_YOURSELF")
				.containsEntry("FORGED_WRONG_SECRET", "PASSED")
				.containsEntry("FORGED_NO_SIGNATURE", "PASSED");
		}
	}

	@Test
	void aRealPaymentIsSentFiveTimesAndOnlyInOneRun() throws Exception {
		setUp();
		this.shop.bugs.add(Shop.Bug.LOOKS_UP_THEN_CREDITS);
		var request = new HashMap<>(request());
		request.put("keepReference", true);
		JsonNode report = attack(request);

		assertThat(report.path("status").stringValue()).isEqualTo("FINISHED");
		assertThat(report.path("results").path(0).path("test").stringValue()).isEqualTo("DUPLICATE_AT_ONCE");
		assertThat(report.path("results").path(0).path("reason").stringValue()).contains("Look up order_1 ");
		assertThat(this.shop.credited("order_1")).as("the double credit shows").isEqualTo(5);
		assertThat(this.shop.received).hasSize(5).allMatch(event -> event.equals(this.json.readTree(PAID)));
		FORGED.forEach(test -> assertThat(outcomes(report)).containsEntry(test, "PASSED"));
		assertThat(outcomes(report).values().stream().filter("SKIPPED"::equals)).hasSize(4);

		// A server that remembers the payment would hide the bug the second time.
		assertThat(call("POST", this.endpoint + "/attack-runs", this.key, request, 409).path("detail").stringValue())
			.contains("Make a new test payment");
		request.put("event", Map.of("body", PAID.replace("order_1", "order_2")));
		attack(request);
		assertThat(this.shop.credited("order_2")).isEqualTo(5);
	}

	@Test
	void aRefusedRealPaymentFailsAndCanBeSentAgain() throws Exception {
		setUp();
		this.shop.bugs.add(Shop.Bug.REJECTS_EVERYTHING);
		var request = new HashMap<>(request());
		request.put("keepReference", true);
		JsonNode report = attack(request);
		assertThat(report.path("status").stringValue()).isEqualTo("STOPPED");
		assertThat(outcomes(report)).containsEntry("DUPLICATE_AT_ONCE", "FAILED").containsEntry("FORGED_WRONG_SECRET", "SKIPPED");

		this.shop.bugs.clear();
		attack(request);
		assertThat(this.shop.credited("order_1")).isEqualTo(1);
	}

	@Test
	void refusingALateWebhookFails() throws Exception {
		setUp();
		this.shop.bugs.add(Shop.Bug.REJECTS_OLD_EVENTS);
		assertThat(outcomes(attack(request()))).containsEntry("LATE", "FAILED").containsEntry("NORMAL", "CHECK_YOURSELF");
	}

	@Test
	void rejectingEverythingIsNotAPass() throws Exception {
		setUp();
		this.shop.bugs.add(Shop.Bug.REJECTS_EVERYTHING);
		JsonNode report = attack(request());
		assertThat(report.path("status").stringValue()).isEqualTo("STOPPED");
		assertThat(outcomes(report)).containsEntry("NORMAL", "FAILED").containsEntry("FORGED_WRONG_SECRET", "SKIPPED");
	}

	@Test
	void skipsTestsItWasNotGivenTheFieldsFor() throws Exception {
		setUp();
		var outcomes = outcomes(attack(Map.of("testServer", true, "event", Map.of("body", PAID), "referencePath",
				"/data/reference")));
		assertThat(outcomes).containsEntry("NORMAL", "CHECK_YOURSELF")
			.containsEntry("FORGED_CHANGED_BODY", "SKIPPED")
			.containsEntry("LATE", "SKIPPED")
			.containsEntry("WRONG_ORDER", "SKIPPED");
	}

	@Test
	void sendsNothingOnceOwnershipIsGone() throws Exception {
		setUp();
		this.shop.verificationCode = "someone-else";
		JsonNode report = attack(request());
		assertThat(report.path("status").stringValue()).isEqualTo("STOPPED");
		assertThat(report.path("problem").stringValue()).contains("code is not in");
		assertThat(this.shop.received).isEmpty();
	}

	@Test
	void usesACaughtWebhook() throws Exception {
		setUp();
		UUID eventId = UUID.randomUUID();
		String ingestKey = this.db.fetchValue(ENDPOINTS.INGEST_KEY, ENDPOINTS.USER_ID.eq(this.userId));
		call("POST", "/internal/events", "test-ingest-token-0123456789",
				Map.of("id", eventId, "ingestKey", ingestKey, "receivedAt", "2026-01-01T00:00:00Z", "headers",
						Map.of("x-provider-signature", "stale"), "body", PAID.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
				200);
		var request = new HashMap<>(request());
		request.put("event", Map.of("eventId", eventId));
		assertThat(outcomes(attack(request)).values()).containsOnly("PASSED", "CHECK_YOURSELF");

		// Someone else's event looks the same as one that does not exist.
		String eve = this.keys.create(newUser(), "test").key();
		String own = "/api/endpoints/" + call("POST", "/api/endpoints", eve,
				Map.of("name", "x", "targetUrl", this.shop.url("/hook")), 201).path("id").stringValue();
		this.shop.verificationCode += "\n" + code(eve);
		call("POST", own + "/verify", eve, null, 200);
		call("PUT", own + "/signature", eve, SCHEME, 200);
		call("POST", own + "/attack-runs", eve, request, 404);
	}

	@Test
	void oneRunAtATimeAndADailyLimit() throws Exception {
		setUp();
		String first = call("POST", this.endpoint + "/attack-runs", this.key, request(), 202).path("id").stringValue();
		call("POST", this.endpoint + "/attack-runs", this.key, request(), 409);
		finished(first);

		UUID endpointId = UUID.fromString(this.endpoint.substring("/api/endpoints/".length()));
		for (int i = 0; i < 19; i++) {
			this.db.insertInto(ATTACK_RUNS)
				.set(ATTACK_RUNS.ID, UUID.randomUUID())
				.set(ATTACK_RUNS.USER_ID, this.userId)
				.set(ATTACK_RUNS.ENDPOINT_ID, endpointId)
				.set(ATTACK_RUNS.REQUEST, JSONB.valueOf("{}"))
				.set(ATTACK_RUNS.STATUS, "FINISHED")
				.execute();
		}
		call("POST", this.endpoint + "/attack-runs", this.key, request(), 429);
		this.db.update(ATTACK_RUNS)
			.set(ATTACK_RUNS.STARTED_AT, OffsetDateTime.now().minusDays(2))
			.where(ATTACK_RUNS.USER_ID.eq(this.userId))
			.execute();
		finished(call("POST", this.endpoint + "/attack-runs", this.key, request(), 202).path("id").stringValue());
	}

	@Test
	void aRestartClosesOpenRuns() throws Exception {
		setUp();
		String id = call("POST", this.endpoint + "/attack-runs", this.key, request(), 202).path("id").stringValue();
		this.runs.start(); // What happens at startup.
		JsonNode report = call("GET", "/api/attack-runs/" + id, this.key, null, 200);
		assertThat(report.path("status").stringValue()).isEqualTo("INTERRUPTED");
	}

	@Test
	void secretsAreShownOnceAndStoredEncrypted() throws Exception {
		verify();
		String secret = call("PUT", this.endpoint + "/signature", this.key, SCHEME, 200).path("secret").stringValue();
		assertThat(call("PUT", this.endpoint + "/signature", this.key, SCHEME, 200).path("secret").isNull()).isTrue();

		var signature = this.db.selectFrom(SIGNATURE_SETTINGS).fetch(SIGNATURE_SETTINGS.SECRET);
		assertThat(signature).isNotEmpty().noneMatch(bytes -> new String(bytes).contains(secret));

		var renew = new HashMap<>(SCHEME);
		renew.put("generateSecret", true);
		assertThat(call("PUT", this.endpoint + "/signature", this.key, renew, 200).path("secret").stringValue())
			.isNotEqualTo(secret);
	}

	@Test
	void showsSavedSetupWithoutSecrets() throws Exception {
		verify();
		JsonNode empty = call("GET", this.endpoint + "/test-setup", this.key, null, 200);
		assertThat(empty.path("signature").isNull() && empty.path("lastRequest").isNull()).isTrue();
		assertThat(signatureSaved()).isFalse();

		String secret = call("PUT", this.endpoint + "/signature", this.key, SCHEME, 200).path("secret").stringValue();
		JsonNode saved = call("GET", this.endpoint + "/test-setup", this.key, null, 200);
		SCHEME.forEach((name, value) -> assertThat(saved.path("signature").path(name).stringValue()).isEqualTo(value));
		assertThat(saved.toString()).doesNotContain(secret);
		assertThat(signatureSaved()).isTrue();
	}

	@Test
	void listsRunsAndKeepsTheEndpointWhileOneIsGoing() throws Exception {
		setUp();
		assertThat(call("GET", this.endpoint + "/attack-runs", this.key, null, 200).size()).isZero();
		this.shop.bugs.add(Shop.Bug.REJECTS_OLD_EVENTS);
		String id = call("POST", this.endpoint + "/attack-runs", this.key, request(), 202).path("id").stringValue();
		call("DELETE", this.endpoint, this.key, null, 409);
		finished(id);

		JsonNode runs = call("GET", this.endpoint + "/attack-runs", this.key, null, 200);
		assertThat(runs.size()).isEqualTo(1);
		assertThat(runs.path(0).path("id").stringValue()).isEqualTo(id);
		assertThat(runs.path(0).path("passed").intValue()).isEqualTo(3);
		assertThat(runs.path(0).path("failed").intValue()).isEqualTo(1);
		assertThat(runs.path(0).path("checkYourself").intValue()).isEqualTo(4);
		assertThat(runs.path(0).path("skipped").intValue()).isZero();
		JsonNode last = call("GET", this.endpoint + "/test-setup", this.key, null, 200).path("lastRequest");
		assertThat(last.path("referencePath").stringValue()).isEqualTo("/data/reference");
		assertThat(last.path("event").path("body").stringValue()).isEqualTo(PAID);

		call("DELETE", this.endpoint, this.key, null, 204);
		call("GET", "/api/attack-runs/" + id, this.key, null, 404);
	}

	@Test
	void refusesUnsafeSettings() throws Exception {
		call("POST", this.endpoint + "/attack-runs", this.key, request(), 409);
		verify();
		call("POST", this.endpoint + "/attack-runs", this.key, request(), 409); // No signature settings yet.
		var live = new HashMap<>(SCHEME);
		live.put("secret", "sk_live_0123456789");
		assertThat(call("PUT", this.endpoint + "/signature", this.key, live, 400).path("detail").stringValue())
			.contains("live key");
		call("PUT", this.endpoint + "/signature", this.key, Map.of("method", "HMAC"), 400);
		call("PUT", this.endpoint + "/signature", this.key, SCHEME, 200);

		var unconfirmed = new HashMap<>(request());
		unconfirmed.remove("testServer");
		call("POST", this.endpoint + "/attack-runs", this.key, unconfirmed, 400);
		var liveData = new HashMap<>(request());
		liveData.put("event", Map.of("body", PAID.replace("\"id\":12345", "\"domain\":\"live\"")));
		call("POST", this.endpoint + "/attack-runs", this.key, liveData, 400);
		assertThat(this.shop.received).isEmpty();
	}

	@Test
	void usersCannotTouchEachOthersTests() throws Exception {
		setUp();
		JsonNode report = attack(request());
		String eve = this.keys.create(newUser(), "test").key();
		call("GET", "/api/attack-runs/" + report.path("id").stringValue(), eve, null, 404);
		call("GET", this.endpoint + "/test-setup", eve, null, 404);
		call("GET", this.endpoint + "/attack-runs", eve, null, 404);
		call("PUT", this.endpoint + "/signature", eve, SCHEME, 404);
		call("POST", this.endpoint + "/attack-runs", eve, request(), 404);
		call("GET", "/api/signature-presets", null, null, 401);
		assertThat(call("GET", "/api/signature-presets", eve, null, 200).size()).isPositive();
	}

	private static Map<String, Object> request() {
		return Map.of("testServer", true, "event", Map.of("body", PAID), "referencePath", "/data/reference",
				"uniquePaths", List.of("/data/id"), "amountPath", "/data/amount", "datePath", "/data/paid_at",
				"earlierEvent", Map.of("body", PENDING));
	}

	private void setUp() throws Exception {
		verify();
		this.shop.secret = call("PUT", this.endpoint + "/signature", this.key, SCHEME, 200).path("secret").stringValue();
	}

	private boolean signatureSaved() throws Exception {
		return call("GET", "/api/endpoints", this.key, null, 200).path(0).path("signatureSaved").booleanValue();
	}

	private void verify() throws Exception {
		this.shop.verificationCode = code(this.key);
		call("POST", this.endpoint + "/verify", this.key, null, 200);
	}

	private JsonNode attack(Map<String, Object> request) throws Exception {
		return finished(call("POST", this.endpoint + "/attack-runs", this.key, request, 202).path("id").stringValue());
	}

	private JsonNode finished(String runId) throws Exception {
		for (int i = 0; i < 300; i++) {
			JsonNode report = call("GET", "/api/attack-runs/" + runId, this.key, null, 200);
			if (!report.path("status").stringValue().equals("RUNNING")) {
				return report;
			}
			Thread.sleep(100);
		}
		throw new AssertionError("The run did not finish");
	}

	private static Map<String, String> outcomes(JsonNode report) {
		return report.path("results")
			.valueStream()
			.collect(Collectors.toMap(r -> r.path("test").stringValue(), r -> r.path("outcome").stringValue()));
	}

	private UUID newUser() {
		return this.accounts.signIn(ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE), "dev");
	}

	private String code(String apiKey) throws Exception {
		return call("GET", "/api/me", apiKey, null, 200).path("verificationCode").stringValue();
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
