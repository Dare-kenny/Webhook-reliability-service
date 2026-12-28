package io.github.darekenny.webhook_reliability_service.attack;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.springframework.stereotype.Component;

/**
 * Encrypts secrets before they are stored, with a key that is not in the database. They cannot be
 * hashed like API keys, because signing needs the original value.
 */
@Component
class SecretBox {

	private static final int NONCE_BYTES = 12;

	private static final int TAG_BITS = 128;

	private final SecureRandom random = new SecureRandom();

	private final SecretKeySpec key;

	SecretBox(WebhookProperties properties) {
		byte[] bytes = Base64.getDecoder().decode(properties.secretsKey());
		if (bytes.length != 32) {
			throw new IllegalStateException("SECRETS_KEY must be 32 bytes in base64");
		}
		this.key = new SecretKeySpec(bytes, "AES");
	}

	/**
	 * {@code place} says where the secret is stored. It is needed to decrypt, so a value copied to
	 * another row is refused. The result is the nonce followed by the ciphertext.
	 */
	byte[] encrypt(String secret, String place) {
		byte[] nonce = new byte[NONCE_BYTES];
		this.random.nextBytes(nonce); // Reusing one with the same key would break AES-GCM.
		byte[] encrypted = run(Cipher.ENCRYPT_MODE, nonce, place, secret.getBytes(StandardCharsets.UTF_8));
		return ByteBuffer.allocate(NONCE_BYTES + encrypted.length).put(nonce).put(encrypted).array();
	}

	String decrypt(byte[] stored, String place) {
		byte[] nonce = new byte[NONCE_BYTES];
		byte[] encrypted = new byte[stored.length - NONCE_BYTES];
		ByteBuffer.wrap(stored).get(nonce).get(encrypted);
		return new String(run(Cipher.DECRYPT_MODE, nonce, place, encrypted), StandardCharsets.UTF_8);
	}

	private byte[] run(int mode, byte[] nonce, String place, byte[] input) {
		try {
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(mode, this.key, new GCMParameterSpec(TAG_BITS, nonce));
			cipher.updateAAD(place.getBytes(StandardCharsets.UTF_8));
			return cipher.doFinal(input);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException("Could not read or write a saved secret. Has SECRETS_KEY changed?", ex);
		}
	}

}
