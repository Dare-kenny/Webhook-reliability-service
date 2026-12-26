package io.github.darekenny.webhook_reliability_service.account;

import java.security.SecureRandom;
import java.util.Base64;

/** Unguessable URL-safe text for keys and codes. */
public final class RandomText {

	private static final SecureRandom RANDOM = new SecureRandom();

	private RandomText() {
	}

	public static String ofBytes(int count) {
		byte[] bytes = new byte[count];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

}
