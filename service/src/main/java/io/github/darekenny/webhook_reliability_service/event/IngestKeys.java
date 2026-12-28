package io.github.darekenny.webhook_reliability_service.event;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.springframework.stereotype.Component;

/**
 * Makes the keys in receiving addresses: 16 random bytes, then the first 8 bytes of their signature.
 * The Worker has the same secret, so it can refuse made-up keys without asking the database.
 */
@Component
public class IngestKeys {

	private static final int RANDOM_BYTES = 16;

	private static final int SIGNATURE_BYTES = 8;

	private final SecureRandom random = new SecureRandom();

	private final SecretKeySpec secret;

	IngestKeys(WebhookProperties properties) {
		this.secret = new SecretKeySpec(properties.ingestKeySecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
	}

	public String create() {
		byte[] bytes = new byte[RANDOM_BYTES];
		this.random.nextBytes(bytes);
		return sign(bytes);
	}

	String sign(byte[] bytes) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(this.secret);
			byte[] key = ByteBuffer.allocate(RANDOM_BYTES + SIGNATURE_BYTES)
				.put(bytes)
				.put(mac.doFinal(bytes), 0, SIGNATURE_BYTES)
				.array();
			return Base64.getUrlEncoder().withoutPadding().encodeToString(key);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex); // Every Java version has HmacSHA256.
		}
	}

}
