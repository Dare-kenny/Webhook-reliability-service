package io.github.darekenny.webhook_reliability_service.attack;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import io.github.darekenny.webhook_reliability_service.outbound.ForwardedHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** A real webhook from the developer's provider, used as a mould. Only the fields they point at are changed,
 * so the service needs no knowledge of the format. */
final class SampleWebhook {

	private static final DateTimeFormatter WITH_SPACE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

	/** JSON pointers such as {@code /data/reference}. All but the reference may be null. */
	record Fields(JsonPointer reference, List<JsonPointer> unique, JsonPointer amount, JsonPointer date) {

		static Fields of(String reference, List<String> unique, String amount, String date) {
			return new Fields(pointer(reference), unique == null ? List.of() : unique.stream().map(Fields::pointer).toList(),
					amount == null ? null : pointer(amount), date == null ? null : pointer(date));
		}

		private static JsonPointer pointer(String text) {
			if (text == null || text.length() < 2 || !text.startsWith("/")) {
				throw badRequest("Field locations look like /data/reference, not: " + text);
			}
			return JsonPointer.compile(text);
		}

	}

	private final JsonMapper json;

	private final Map<String, String> headers;

	private final JsonNode body;

	private final Fields fields;

	private SampleWebhook(JsonMapper json, Map<String, String> headers, JsonNode body, Fields fields) {
		this.json = json;
		this.headers = headers;
		this.body = body;
		this.fields = fields;
	}

	static SampleWebhook of(JsonMapper json, Map<String, String> received, byte[] body, Fields fields) {
		JsonNode root;
		try {
			// Decimals, because 1.50 must not turn into 1.5.
			root = json.reader()
				.with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
				.without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
				.readTree(body);
		}
		catch (JacksonException ex) {
			throw badRequest("Attack tests need a webhook with a JSON body");
		}
		if (!root.at(fields.reference()).isString()) {
			throw badRequest("There is no text at " + fields.reference() + " in the webhook");
		}
		Map<String, String> headers = ForwardedHeaders.of(received);
		// These belong to the original body. A provider may send several, and all of them are now wrong.
		headers.keySet().removeIf(name -> name.toLowerCase(Locale.ROOT).contains("signature"));
		headers.putIfAbsent("Content-Type", "application/json");
		return new SampleWebhook(json, headers, root, fields);
	}

	/** A copy, for the caller to change. */
	Map<String, String> headers() {
		return ForwardedHeaders.of(this.headers);
	}

	/** The payment reference as it was given. */
	String reference() {
		return this.body.at(this.fields.reference()).stringValue();
	}

	/** Every value as it was given. Without spaces between them, which is how providers send JSON. */
	byte[] unchanged() {
		return this.json.writeValueAsBytes(this.body);
	}

	/** Dated now, so that only the late test sends an old date. */
	byte[] fresh(String reference) {
		return this.json.writeValueAsBytes(copy(reference, Duration.ZERO));
	}

	/** Empty when no date was pointed at, or it is in a format that is not understood. */
	Optional<byte[]> dated(String reference, Duration ago) {
		if (this.fields.date() == null || dateLike(this.body.at(this.fields.date()), Instant.now()) == null) {
			return Optional.empty();
		}
		return Optional.of(this.json.writeValueAsBytes(copy(reference, ago)));
	}

	/** The same webhook asking for more money. Empty when no amount was pointed at. */
	Optional<byte[]> withLargerAmount(byte[] original) {
		if (this.fields.amount() == null) {
			return Optional.empty();
		}
		JsonNode root = this.json.reader()
			.with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
			.without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
			.readTree(original);
		JsonNode amount = root.at(this.fields.amount());
		if (amount.isNumber()) {
			BigDecimal larger = amount.decimalValue().add(BigDecimal.ONE);
			replace(root, this.fields.amount(),
					amount.isIntegralNumber() ? NODES.numberNode(larger.toBigInteger()) : NODES.numberNode(larger));
		}
		else if (amount.isString()) {
			try {
				String larger = new BigDecimal(amount.stringValue()).add(BigDecimal.ONE).toPlainString();
				replace(root, this.fields.amount(), NODES.stringNode(larger));
			}
			catch (NumberFormatException ex) {
				return Optional.empty();
			}
		}
		else {
			return Optional.empty();
		}
		return Optional.of(this.json.writeValueAsBytes(root));
	}

	private JsonNode copy(String reference, Duration ago) {
		JsonNode root = this.body.deepCopy();
		replace(root, this.fields.reference(), NODES.stringNode(reference));
		for (JsonPointer pointer : this.fields.unique()) {
			JsonNode current = root.at(pointer);
			if (current.isIntegralNumber()) {
				replace(root, pointer, NODES.numberNode(ThreadLocalRandom.current().nextLong(1_000_000_000L, 1L << 53)));
			}
			else if (current.isString()) {
				replace(root, pointer, NODES.stringNode(TestReference.next()));
			}
		}
		if (this.fields.date() != null) {
			JsonNode date = dateLike(root.at(this.fields.date()), Instant.now().minus(ago));
			if (date != null) {
				replace(root, this.fields.date(), date);
			}
		}
		return root;
	}

	/** The moment in the same format as the example, or null when that format is not known. */
	private static JsonNode dateLike(JsonNode example, Instant moment) {
		Instant time = moment.truncatedTo(ChronoUnit.MILLIS);
		if (example.isIntegralNumber()) {
			// Seconds since 1970 reach 100 billion in the year 5138, so anything larger is milliseconds.
			boolean millis = example.longValue() > 100_000_000_000L;
			return NODES.numberNode(millis ? time.toEpochMilli() : time.getEpochSecond());
		}
		if (!example.isString()) {
			return null;
		}
		String text = example.stringValue();
		try {
			ZoneOffset offset = OffsetDateTime.parse(text).getOffset();
			return NODES.stringNode(DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atOffset(offset)));
		}
		catch (DateTimeParseException ex) {
			// Not this format. Try the next one.
		}
		for (DateTimeFormatter format : List.of(DateTimeFormatter.ISO_LOCAL_DATE_TIME, WITH_SPACE)) {
			try {
				LocalDateTime.parse(text, format);
				return NODES.stringNode(format.format(time.atOffset(ZoneOffset.UTC)));
			}
			catch (DateTimeParseException ex) {
				// Not this format. Try the next one.
			}
		}
		return null;
	}

	private static void replace(JsonNode root, JsonPointer pointer, JsonNode value) {
		JsonNode parent = root.at(pointer.head());
		JsonPointer last = pointer.last();
		if (parent instanceof ObjectNode object) {
			object.set(last.getMatchingProperty(), value);
		}
		else if (parent instanceof ArrayNode array) {
			array.set(last.getMatchingIndex(), value);
		}
	}

	private static ResponseStatusException badRequest(String message) {
		return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
	}

}
