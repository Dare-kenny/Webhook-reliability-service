package io.github.darekenny.webhook_reliability_service.monitoring;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.stream.Collectors;

import io.github.darekenny.webhook_reliability_service.TestcontainersConfiguration;
import io.github.darekenny.webhook_reliability_service.account.Accounts;
import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;
import static org.assertj.core.api.Assertions.assertThat;

/** Runs with the same settings as compose.yaml: the numbers are on their own port. */
@Import(TestcontainersConfiguration.class)
@AutoConfigureMetrics
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "management.server.port=0", "management.endpoints.web.exposure.include=health,prometheus",
				"webhooks.delivery.concurrency=1" })
class MetricsTests {

	@Autowired
	Metrics metrics;

	@Autowired
	Accounts accounts;

	@Autowired
	DSLContext db;

	@Value("${local.server.port}")
	int port;

	@Value("${local.management.port}")
	int privatePort;

	@Test
	void theNumbersAreOnlyOnThePrivatePort() throws Exception {
		assertThat(get(this.privatePort, "/actuator/prometheus").statusCode()).isEqualTo(200);
		assertThat(get(this.port, "/actuator/prometheus").statusCode()).isEqualTo(404);
		assertThat(get(this.privatePort, "/api/me").statusCode()).as("nothing else moved there").isNotEqualTo(200);
		assertThat(get(this.port, "/livez").statusCode()).as("the Worker's wake-up call").isEqualTo(200);
	}

	@Test
	void showsWhatIsWaitingWithoutSayingWhose() throws Exception {
		UUID user = this.accounts.signIn(77, "private-login");
		UUID endpoint = UUID.randomUUID();
		this.db.insertInto(ENDPOINTS)
			.set(ENDPOINTS.ID, endpoint)
			.set(ENDPOINTS.USER_ID, user)
			.set(ENDPOINTS.NAME, "private-name")
			.set(ENDPOINTS.INGEST_KEY, "private-key")
			.set(ENDPOINTS.TARGET_URL, "http://private-host.invalid")
			.execute();
		delivery(endpoint, OffsetDateTime.now().plusHours(1));
		delivery(endpoint, OffsetDateTime.now().plusHours(1));

		String numbers = get(this.privatePort, "/actuator/prometheus").body();
		assertThat(numbers).contains("webhooks_waiting_retry 2.0")
			.contains("webhooks_waiting_now 0.0")
			.contains("webhooks_waiting_late_seconds 0.0")
			.contains("webhooks_received_total{outcome=\"STORED\"} 0.0")
			.contains("webhooks_tests_total{outcome=\"FAILED\"} 0.0")
			.contains("webhooks_slots_limit 1.0");
		assertThat(numbers).doesNotContain("private-", user.toString(), endpoint.toString());
	}

	@Test
	void sortsAttemptsByWhatTheServerDid() throws Exception {
		this.metrics.sending(() -> {
			assertThat(body()).contains("webhooks_slots_used 1.0");
			return CallResult.reply(200, "ok");
		});
		this.metrics.sending(() -> CallResult.reply(500, "broken"));
		this.metrics.sending(() -> CallResult.failed("No full reply"));

		String attempts = body().lines().filter(line -> line.startsWith("webhooks_")).collect(Collectors.joining("\n"));
		assertThat(attempts).contains("webhooks_slots_used 0.0")
			.contains("webhooks_attempts_seconds_count{result=\"succeeded\"} 1")
			.contains("webhooks_attempts_seconds_count{result=\"refused\"} 1")
			.contains("webhooks_attempts_seconds_count{result=\"no_answer\"} 1")
			.contains("webhooks_attempts_seconds_bucket{result=\"succeeded\",le=\"15.0\"} 1");
	}

	private void delivery(UUID endpoint, OffsetDateTime dueAt) {
		UUID event = UUID.randomUUID();
		this.db.insertInto(EVENTS)
			.set(EVENTS.ID, event)
			.set(EVENTS.ENDPOINT_ID, endpoint)
			.set(EVENTS.HEADERS, JSONB.valueOf("{}"))
			.set(EVENTS.BODY, new byte[0])
			.set(EVENTS.RECEIVED_AT, OffsetDateTime.now())
			.execute();
		this.db.insertInto(DELIVERIES)
			.set(DELIVERIES.ID, UUID.randomUUID())
			.set(DELIVERIES.EVENT_ID, event)
			.set(DELIVERIES.DUE_AT, dueAt)
			.execute();
	}

	private String body() {
		try {
			return get(this.privatePort, "/actuator/prometheus").body();
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static HttpResponse<String> get(int port, String path) throws Exception {
		try (HttpClient http = HttpClient.newHttpClient()) {
			return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
					HttpResponse.BodyHandlers.ofString());
		}
	}

}
