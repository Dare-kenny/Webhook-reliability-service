package io.github.darekenny.webhook_reliability_service.attack;

import java.time.Instant;

import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Algorithm;
import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Encoding;
import io.github.darekenny.webhook_reliability_service.attack.SignatureScheme.Method;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class SignatureSchemeTests {

	private static final Instant NOW = Instant.ofEpochSecond(1766700000);

	/** Test case 2 of RFC 4231, so the expected values do not come from this code. */
	private static final byte[] TEXT = "what do ya want for nothing?".getBytes(UTF_8);

	@Test
	void matchesThePublishedHmacValues() {
		assertThat(hmac(Algorithm.SHA256, Encoding.HEX, null, null).sign(TEXT, "Jefe", NOW)).containsOnly(
				org.assertj.core.api.Assertions.entry("X-Sig", "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"));
		assertThat(hmac(Algorithm.SHA512, Encoding.HEX, null, null).sign(TEXT, "Jefe", NOW).get("x-sig"))
			.isEqualTo("164b7a7bfcf819e2e395fbe73b56e0a387bd64222e831fd610270cd7ea250554"
					+ "9758bf75c05a994a6d034f65f8f0e6fdcaeab1a34d4a6b4b636e070a38bce737");
		assertThat(hmac(Algorithm.SHA256, Encoding.BASE64, null, null).sign(TEXT, "Jefe", NOW).get("x-sig"))
			.isEqualTo("W9zBRr9gdU5qBCQmCJV1x1oAPwidJzmDnexYuWTsOEM=");
		// Computed separately with Python: base64 of the hex text of HMAC SHA-1.
		assertThat(hmac(Algorithm.SHA1, Encoding.HEX_THEN_BASE64, null, null).sign(TEXT, "Jefe", NOW).get("x-sig"))
			.isEqualTo("ZWZmY2RmNmFlNWViMmZhMmQyNzQxNmQ1ZjE4NGRmOWMyNTlhN2M3OQ==");
	}

	@Test
	void fillsInBothTemplates() {
		var scheme = hmac(Algorithm.SHA256, Encoding.HEX, "what do ya {body}", "t={timestamp},v1={signature}");
		assertThat(scheme.sign("want for nothing?".getBytes(UTF_8), "Jefe", NOW).get("x-sig")).isEqualTo(
				"t=1766700000,v1=5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
	}

	@Test
	void signsTheTimestampThatItSends() {
		var scheme = new SignatureScheme(Method.HMAC, "X-Sig", "X-Time", Algorithm.SHA256, Encoding.HEX,
				"{timestamp}.{body}", null)
			.normalized();
		var same = hmac(Algorithm.SHA256, Encoding.HEX, "1766700000.{body}", null);
		assertThat(scheme.findProblem()).isEmpty();
		assertThat(scheme.sign(TEXT, "k", NOW)).containsEntry("X-Time", "1766700000")
			.containsEntry("X-Sig", same.sign(TEXT, "k", NOW).get("X-Sig"));
	}

	@Test
	void sendsATokenAsItIs() {
		var scheme = new SignatureScheme(Method.TOKEN, "Authorization", null, null, null, null, "Bearer {signature}")
			.normalized();
		assertThat(scheme.findProblem()).isEmpty();
		assertThat(scheme.sign(TEXT, "abc", NOW)).containsEntry("Authorization", "Bearer abc");
	}

	@Test
	void refusesSettingsThatCannotWork() {
		assertThat(hmac(Algorithm.SHA256, Encoding.HEX, "{timestamp}.{body}", null).findProblem()).isPresent();
		assertThat(hmac(Algorithm.SHA256, Encoding.HEX, "no body", null).findProblem()).isPresent();
		assertThat(hmac(Algorithm.SHA256, Encoding.HEX, "{body}{id}", null).findProblem()).isPresent();
		assertThat(hmac(Algorithm.SHA256, Encoding.HEX, null, "{signature}\r\nEvil: 1").findProblem()).isPresent();
		assertThat(hmac(null, Encoding.HEX, null, null).findProblem()).isPresent();
		for (String header : new String[] { null, "", "Host", "content-type", "Content-Length", "a b", "a:b" }) {
			assertThat(new SignatureScheme(Method.TOKEN, header, null, null, null, null, null).normalized().findProblem())
				.as(header)
				.isPresent();
		}
	}

	/** So that a developer never has to say which provider they use. */
	@Test
	void knownSignsInEveryWayAtOnce() {
		var known = new SignatureScheme(Method.KNOWN, null, null, null, null, null, null).normalized();
		var headers = known.sign(TEXT, "Jefe", NOW);
		assertThat(known.findProblem()).isEmpty();
		assertThat(headers).hasSize(SignaturePresets.ALL.size());
		assertThat(headers.keySet()).containsExactlyInAnyOrderElementsOf(known.signatureHeaders());
		SignaturePresets.ALL.forEach(preset -> assertThat(headers).as(preset.name())
			.containsAllEntriesOf(preset.settings().sign(TEXT, "Jefe", NOW)));
		assertThat(headers.get("x-squad-encrypted-body")).startsWith("164B7A7BFCF819E2");
		assertThat(headers).containsEntry("verif-hash", "Jefe");
	}

	@Test
	void presetsAreUsable() {
		assertThat(SignaturePresets.ALL).isNotEmpty()
			.allSatisfy(preset -> assertThat(preset.settings().findProblem()).isEmpty());
	}

	private static SignatureScheme hmac(Algorithm algorithm, Encoding encoding, String signedText, String headerValue) {
		return new SignatureScheme(Method.HMAC, "X-Sig", null, algorithm, encoding, signedText, headerValue)
			.normalized();
	}

}
