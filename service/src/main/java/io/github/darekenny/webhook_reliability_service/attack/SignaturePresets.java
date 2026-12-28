package io.github.darekenny.webhook_reliability_service.attack;

import java.util.List;

import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Algorithm;
import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Encoding;
import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Method;

/**
 * Ready-made settings for known providers. They only fill in a form: nothing else in the service
 * knows a provider by name. A provider with no preset works the same way.
 */
public final class SignaturePresets {

	public record Preset(String name, SignatureScheme settings) {
	}

	public static final List<Preset> ALL = List.of(
			new Preset("Paystack (x-paystack-signature)", hmacOfBody("x-paystack-signature", Algorithm.SHA512, Encoding.HEX)),
			new Preset("Monnify", hmacOfBody("monnify-signature", Algorithm.SHA512, Encoding.HEX)),
			new Preset("Anchor", hmacOfBody("x-anchor-signature", Algorithm.SHA1, Encoding.HEX_THEN_BASE64)));

	private SignaturePresets() {
	}

	private static SignatureScheme hmacOfBody(String header, Algorithm algorithm, Encoding encoding) {
		return new SignatureScheme(Method.HMAC, header, null, algorithm, encoding, null, null).normalized();
	}

}
