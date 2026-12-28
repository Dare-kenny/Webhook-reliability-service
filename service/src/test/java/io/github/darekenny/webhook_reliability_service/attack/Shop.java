package io.github.darekenny.webhook_reliability_service.attack;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;

/** A developer's payment handler. It is correct unless a bug is switched on. */
class Shop implements AutoCloseable {

	enum Bug {

		REJECTS_EVERYTHING, NO_SIGNATURE_CHECK, ACCEPTS_MISSING_SIGNATURE, NO_MEMORY, LOOKS_UP_THEN_CREDITS,
		REJECTS_OLD_EVENTS, PENDING_UNDOES_PAYMENT, CHECK_ALWAYS_SAYS_ONE

	}

	final Set<Bug> bugs = EnumSet.noneOf(Bug.class);

	final List<JsonNode> received = new CopyOnWriteArrayList<>();

	/** Credits given after the reply, as a handler with a background queue does. */
	volatile Duration creditDelay = Duration.ZERO;

	volatile String verificationCode = "";

	volatile String secret = "not set yet";

	volatile String checkSecret = "not set yet";

	private final Map<String, Integer> credits = new ConcurrentHashMap<>();

	private final JsonMapper json = JsonMapper.builder().build();

	private final HttpServer server;

	Shop() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		this.server.createContext("/hook", this::webhook);
		this.server.createContext("/credits", this::credits);
		this.server.createContext("/.well-known/webhook-reliability.txt",
				exchange -> reply(exchange, 200, this.verificationCode));
		this.server.start();
	}

	String url(String path) {
		return "http://localhost:" + this.server.getAddress().getPort() + path;
	}

	@Override
	public void close() {
		this.server.stop(0);
	}

	private void webhook(HttpExchange exchange) throws IOException {
		byte[] body = exchange.getRequestBody().readAllBytes();
		String signature = exchange.getRequestHeaders().getFirst("X-Provider-Signature");
		boolean genuine = genuine(signature, body) || this.bugs.contains(Bug.NO_SIGNATURE_CHECK)
				|| (signature == null && this.bugs.contains(Bug.ACCEPTS_MISSING_SIGNATURE));
		if (!genuine || this.bugs.contains(Bug.REJECTS_EVERYTHING)) {
			reply(exchange, 401, "bad signature");
			return;
		}
		JsonNode event = this.json.readTree(body);
		this.received.add(event);
		String reference = event.at("/data/reference").stringValue();
		OffsetDateTime paidAt = OffsetDateTime.parse(event.at("/data/paid_at").stringValue());
		if (this.bugs.contains(Bug.REJECTS_OLD_EVENTS) && paidAt.isBefore(OffsetDateTime.now().minusHours(1))) {
			reply(exchange, 400, "too old");
			return;
		}
		if (this.creditDelay.isZero()) {
			apply(event, reference);
			reply(exchange, 200, "ok");
		}
		else {
			reply(exchange, 200, "ok");
			pause(this.creditDelay);
			apply(event, reference);
		}
	}

	private void apply(JsonNode event, String reference) {
		if (event.path("event").asString().equals("payment.pending")) {
			if (this.bugs.contains(Bug.PENDING_UNDOES_PAYMENT)) {
				this.credits.remove(reference);
			}
		}
		else if (this.bugs.contains(Bug.NO_MEMORY)) {
			this.credits.merge(reference, 1, Integer::sum);
		}
		else if (this.bugs.contains(Bug.LOOKS_UP_THEN_CREDITS)) {
			if (!this.credits.containsKey(reference)) {
				pause(Duration.ofMillis(50));
				this.credits.merge(reference, 1, Integer::sum);
			}
		}
		else {
			this.credits.putIfAbsent(reference, 1); // One step, like a unique constraint.
		}
	}

	private void credits(HttpExchange exchange) throws IOException {
		String reference = exchange.getRequestURI().getQuery().replaceFirst("^reference=", "");
		String[] parts = exchange.getRequestHeaders().getFirst("Webhook-Check-Signature").split(",v1=");
		String expected = hmac(this.checkSecret, (parts[0].substring(2) + "." + reference).getBytes(UTF_8));
		if (!parts[1].equals(expected)) {
			reply(exchange, 401, "");
			return;
		}
		int count = this.bugs.contains(Bug.CHECK_ALWAYS_SAYS_ONE) ? 1 : this.credits.getOrDefault(reference, 0);
		reply(exchange, 200, "{\"reference\":\"" + reference + "\",\"credits\":" + count + "}");
	}

	/** Expects t=TIME,v1=HMAC of "TIME.BODY". */
	private boolean genuine(String header, byte[] body) {
		if (header == null || !header.matches("t=\\d+,v1=[0-9a-f]{64}")) {
			return false;
		}
		String[] parts = header.split(",v1=");
		String expected = hmac(this.secret, (parts[0].substring(2) + "." + new String(body, UTF_8)).getBytes(UTF_8));
		return MessageDigest.isEqual(expected.getBytes(UTF_8), parts[1].getBytes(UTF_8));
	}

	private static String hmac(String secret, byte[] text) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256"));
			return HexFormat.of().formatHex(mac.doFinal(text));
		}
		catch (java.security.GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void reply(HttpExchange exchange, int status, String text) throws IOException {
		byte[] bytes = text.getBytes(UTF_8);
		exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}

	private static void pause(Duration time) {
		try {
			Thread.sleep(time);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
