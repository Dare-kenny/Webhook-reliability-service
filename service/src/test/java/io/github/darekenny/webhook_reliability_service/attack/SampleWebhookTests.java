package io.github.darekenny.webhook_reliability_service.attack;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SampleWebhookTests {

	private static final String BODY = """
			{"id":7,"items":[{"ref":"old","sum":"99.50"}],"fee":1.50,"at":"2025-01-01T10:00:00+01:00","name":"Adé"}""";

	private final JsonMapper json = JsonMapper.builder().build();

	@Test
	void changesOnlyTheChosenFields() {
		SampleWebhook sample = sample(BODY, "/items/0/ref", List.of("/id"), "/items/0/sum", null);
		String fresh = new String(sample.fresh("new"), UTF_8);
		assertThat(fresh).isEqualTo(BODY.replace("old", "new").replace("\"id\":7", "\"id\":" + tree(fresh).path("id")));
		assertThat(tree(fresh).path("id").longValue()).isNotEqualTo(7);

		String larger = new String(sample.withLargerAmount(fresh.getBytes(UTF_8)).orElseThrow(), UTF_8);
		assertThat(larger).isEqualTo(fresh.replace("99.50", "100.50"));
	}

	@Test
	void writesDatesInTheFormatTheyCameIn() {
		for (String date : new String[] { "\"2025-01-01T10:00:00+01:00\"", "\"2025-01-01T10:00:00.000Z\"",
				"\"2025-01-01T10:00:00\"", "\"2025-01-01 10:00:00\"", "1735722000", "1735722000000" }) {
			String body = "{\"ref\":\"a\",\"at\":" + date + "}";
			SampleWebhook sample = sample(body, "/ref", null, null, "/at");
			String now = tree(new String(sample.fresh("a"), UTF_8)).path("at").asString();
			String late = tree(new String(sample.dated("a", Duration.ofHours(24)).orElseThrow(), UTF_8)).path("at").asString();
			assertThat(late).as(date).isNotEqualTo(now);
			assertThat(late.contains("T")).isEqualTo(date.contains("T"));
		}
		String seconds = tree(new String(sample("{\"ref\":\"a\",\"at\":1735722000}", "/ref", null, null, "/at")
			.dated("a", Duration.ofHours(24)).orElseThrow(), UTF_8)).path("at").asString();
		assertThat(Instant.now().getEpochSecond() - Long.parseLong(seconds)).isBetween(86400L, 86410L);
	}

	@Test
	void saysWhenAFieldCannotBeUsed() {
		assertThat(sample("{\"ref\":\"a\",\"at\":\"yesterday\"}", "/ref", null, null, "/at").dated("a", Duration.ZERO))
			.isEmpty();
		assertThat(sample("{\"ref\":\"a\"}", "/ref", null, "/amount", null).withLargerAmount("{}".getBytes(UTF_8)))
			.isEmpty();
		for (String reference : new String[] { "/nope", "ref", "/", null }) {
			assertThatThrownBy(() -> sample("{\"ref\":\"a\"}", reference, null, null, null))
				.isInstanceOf(ResponseStatusException.class);
		}
		assertThatThrownBy(() -> sample("ref=a", "/ref", null, null, null)).isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void dropsSignaturesOfTheOriginalBody() {
		var headers = SampleWebhook.of(this.json,
				Map.of("X-Provider-Signature", "abc", "Host", "x", "X-Event", "paid", "Content-Length", "3"),
				"{\"ref\":\"a\"}".getBytes(UTF_8), SampleWebhook.Fields.of("/ref", null, null, null))
			.headers();
		assertThat(headers).containsOnlyKeys("Content-Type", "X-Event");
	}

	private SampleWebhook sample(String body, String reference, List<String> unique, String amount, String date) {
		return SampleWebhook.of(this.json, Map.of(), body.getBytes(UTF_8),
				SampleWebhook.Fields.of(reference, unique, amount, date));
	}

	private JsonNode tree(String text) {
		return this.json.readTree(text);
	}

}
