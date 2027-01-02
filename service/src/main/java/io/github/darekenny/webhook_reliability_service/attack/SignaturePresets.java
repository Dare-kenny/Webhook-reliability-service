package io.github.darekenny.webhook_reliability_service.attack;

import java.util.List;

import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Algorithm;
import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Encoding;
import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Method;

/** How known providers sign, from their own documentation. Nothing else knows a provider by name, and a
 * developer can describe one that is not here. */
public final class SignaturePresets {

	public record Preset(String name, SignatureScheme settings) {
	}

	public static final List<Preset> ALL = List.of(
			new Preset("Paystack", hmacOfBody("x-paystack-signature", Algorithm.SHA512, Encoding.HEX)),
			new Preset("Monnify", hmacOfBody("monnify-signature", Algorithm.SHA512, Encoding.HEX)),
			new Preset("Anchor", hmacOfBody("x-anchor-signature", Algorithm.SHA1, Encoding.HEX_THEN_BASE64)),
			new Preset("Fincra", hmacOfBody("signature", Algorithm.SHA512, Encoding.HEX)),
			new Preset("Squad", hmacOfBody("x-squad-encrypted-body", Algorithm.SHA512, Encoding.HEX_UPPERCASE)),
			new Preset("Flutterwave",
					new SignatureScheme(Method.TOKEN, "verif-hash", null, null, null, null, null).normalized()));

	private SignaturePresets() {
	}

	private static SignatureScheme hmacOfBody(String header, Algorithm algorithm, Encoding encoding) {
		return new SignatureScheme(Method.HMAC, header, null, algorithm, encoding, null, null).normalized();
	}

}
