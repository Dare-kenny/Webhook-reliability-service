package io.github.darekenny.webhook_reliability_service.attack;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.github.darekenny.webhook_reliability_service.outbound.ForwardedHeaders;

/** How a provider signs webhooks, described by the developer. {@code signedText} and {@code headerValue} are
 * templates, which lets one class cover many providers. */
public record SignatureScheme(Method method, String header, String timestampHeader, Algorithm algorithm,
		Encoding encoding, String signedText, String headerValue) {

	public enum Method {

		/** The ways of all the providers in SignaturePresets together. A server reads only the header it expects. */
		KNOWN,

		/** A signature computed from the body and a secret. */
		HMAC,

		/** The secret itself is sent, and is the same every time. */
		TOKEN,

		NONE

	}

	public enum Algorithm {

		/** Old, but some providers still use it. */
		SHA1("HmacSHA1"), SHA256("HmacSHA256"), SHA512("HmacSHA512");

		private final String javaName;

		Algorithm(String javaName) {
			this.javaName = javaName;
		}

	}

	public enum Encoding {

		HEX, HEX_UPPERCASE, BASE64,

		/** Written as hex, and that text is then written as base64. */
		HEX_THEN_BASE64

	}

	private static final String BODY = "{body}";

	private static final String TIMESTAMP = "{timestamp}";

	private static final String SIGNATURE = "{signature}";

	private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9_-]{1,100}");

	private static final Pattern TEMPLATE = Pattern.compile("[\\x20-\\x7e]{1,200}");

	private static final Pattern PLACEHOLDER = Pattern.compile("\\{[A-Za-z]+}");

	/** Fills in the common choices and drops settings that the method does not use. */
	public SignatureScheme normalized() {
		return switch (this.method) {
			case KNOWN, NONE -> new SignatureScheme(this.method, null, null, null, null, null, null);
			case TOKEN -> new SignatureScheme(Method.TOKEN, this.header, null, null, null, null,
					orElse(this.headerValue, SIGNATURE));
			case HMAC -> new SignatureScheme(Method.HMAC, this.header, this.timestampHeader, this.algorithm,
					this.encoding, orElse(this.signedText, BODY), orElse(this.headerValue, SIGNATURE));
		};
	}

	/** Expects a normalized scheme. Empty when it can be used. */
	public Optional<String> findProblem() {
		if (this.method == Method.NONE || this.method == Method.KNOWN) {
			return Optional.empty();
		}
		if (!usableHeader(this.header) || (this.timestampHeader != null && !usableHeader(this.timestampHeader))) {
			return Optional.of("header and timestampHeader must be header names that a provider could use");
		}
		if (this.header.equalsIgnoreCase(this.timestampHeader)) {
			return Optional.of("header and timestampHeader must be different");
		}
		if (!usableTemplate(this.headerValue, SIGNATURE, this.method == Method.HMAC)) {
			return Optional.of("headerValue must contain {signature} once, and for HMAC may contain {timestamp}");
		}
		if (this.method == Method.TOKEN) {
			return Optional.empty();
		}
		if (this.algorithm == null || this.encoding == null) {
			return Optional.of("HMAC needs an algorithm and an encoding");
		}
		if (!usableTemplate(this.signedText, BODY, true)) {
			return Optional.of("signedText must contain {body} once, and may contain {timestamp}");
		}
		if (this.signedText.contains(TIMESTAMP) && this.timestampHeader == null
				&& !this.headerValue.contains(TIMESTAMP)) {
			return Optional.of("The timestamp is signed but never sent. Set timestampHeader, "
					+ "or put {timestamp} in headerValue");
		}
		return Optional.empty();
	}

	/** The headers that go with this body. */
	Map<String, String> sign(byte[] body, String secret, Instant now) {
		Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		if (this.method == Method.NONE) {
			return headers;
		}
		if (this.method == Method.KNOWN) {
			SignaturePresets.ALL.forEach(preset -> headers.putAll(preset.settings().sign(body, secret, now)));
			return headers;
		}
		String timestamp = String.valueOf(now.getEpochSecond());
		String signature = (this.method == Method.TOKEN) ? secret : hmac(body, secret, timestamp);
		headers.put(this.header, this.headerValue.replace(TIMESTAMP, timestamp).replace(SIGNATURE, signature));
		if (this.timestampHeader != null) {
			headers.put(this.timestampHeader, timestamp);
		}
		return headers;
	}

	/** The headers a webhook without a signature must not have. */
	List<String> signatureHeaders() {
		return switch (this.method) {
			case NONE -> List.of();
			case KNOWN -> SignaturePresets.ALL.stream().map(preset -> preset.settings().header()).toList();
			case HMAC, TOKEN -> List.of(this.header);
		};
	}

	private String hmac(byte[] body, String secret, String timestamp) {
		int split = this.signedText.indexOf(BODY);
		ByteArrayOutputStream text = new ByteArrayOutputStream();
		text.writeBytes(utf8(this.signedText.substring(0, split).replace(TIMESTAMP, timestamp)));
		text.writeBytes(body); // As bytes, because turning it into text could change it.
		text.writeBytes(utf8(this.signedText.substring(split + BODY.length()).replace(TIMESTAMP, timestamp)));
		byte[] signature = hmac(this.algorithm, secret, text.toByteArray());
		return switch (this.encoding) {
			case HEX -> HexFormat.of().formatHex(signature);
			case HEX_UPPERCASE -> HexFormat.of().withUpperCase().formatHex(signature);
			case BASE64 -> Base64.getEncoder().encodeToString(signature);
			case HEX_THEN_BASE64 -> Base64.getEncoder().encodeToString(utf8(HexFormat.of().formatHex(signature)));
		};
	}

	static byte[] hmac(Algorithm algorithm, String secret, byte[] text) {
		try {
			Mac mac = Mac.getInstance(algorithm.javaName);
			mac.init(new SecretKeySpec(utf8(secret), algorithm.javaName));
			return mac.doFinal(text);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex); // Every Java runtime has these algorithms.
		}
	}

	private static boolean usableHeader(String name) {
		return name != null && HEADER_NAME.matcher(name).matches() && !ForwardedHeaders.isConnectionOnly(name)
				&& !name.equalsIgnoreCase("content-type");
	}

	private static boolean usableTemplate(String template, String required, boolean timestampAllowed) {
		if (!TEMPLATE.matcher(template).matches() || template.split(Pattern.quote(required), -1).length != 2) {
			return false;
		}
		String rest = template.replace(required, "");
		return !PLACEHOLDER.matcher(timestampAllowed ? rest.replace(TIMESTAMP, "") : rest).find();
	}

	private static String orElse(String value, String fallback) {
		return (value == null) ? fallback : value;
	}

	private static byte[] utf8(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

}
