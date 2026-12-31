package io.github.darekenny.webhook_reliability_service.attack;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import io.github.darekenny.webhook_reliability_service.account.RandomText;
import io.github.darekenny.webhook_reliability_service.jooq.tables.records.SignatureSettingsRecord;
import org.jooq.DSLContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.SIGNATURE_SETTINGS;

/** Saves how an endpoint is signed. Callers make sure the endpoint is the user's own. */
@Service
public class AttackSettings {

	private static final Pattern SECRET = Pattern.compile("[\\x21-\\x7e]{8,500}");

	private static final Pattern LIVE_KEY = Pattern.compile("(^|[_-])live[_-]", Pattern.CASE_INSENSITIVE);

	private final DSLContext db;

	private final SecretBox box;

	AttackSettings(DSLContext db, SecretBox box) {
		this.db = db;
		this.box = box;
	}

	record Signing(SignatureScheme scheme, String secret) {
	}

	/** {@code secret} is set only when the service has just made it. It is never shown again. */
	public record SavedSignature(SignatureScheme settings, String secret) {
	}

	public SavedSignature saveSignature(UUID endpointId, SignatureScheme requested, String ownSecret,
			boolean newSecret) {
		SignatureScheme scheme = requested.normalized();
		scheme.findProblem().ifPresent(problem -> {
			throw badRequest(problem);
		});
		if (ownSecret != null) {
			requireTestSecret(ownSecret);
		}
		byte[] stored = null;
		String made = null;
		if (scheme.method() != SignatureScheme.Method.NONE) {
			byte[] current = this.db.select(SIGNATURE_SETTINGS.SECRET)
				.from(SIGNATURE_SETTINGS)
				.where(SIGNATURE_SETTINGS.ENDPOINT_ID.eq(endpointId))
				.fetchOne(SIGNATURE_SETTINGS.SECRET);
			if (ownSecret != null) {
				stored = this.box.encrypt(ownSecret, signaturePlace(endpointId));
			}
			else if (current != null && !newSecret) {
				stored = current;
			}
			else {
				made = "wrs_test_secret_" + RandomText.ofBytes(32);
				stored = this.box.encrypt(made, signaturePlace(endpointId));
			}
		}
		var row = this.db.newRecord(SIGNATURE_SETTINGS);
		row.setEndpointId(endpointId);
		row.setMethod(scheme.method().name());
		row.setHeader(scheme.header());
		row.setTimestampHeader(scheme.timestampHeader());
		row.setAlgorithm(scheme.algorithm() == null ? null : scheme.algorithm().name());
		row.setEncoding(scheme.encoding() == null ? null : scheme.encoding().name());
		row.setSignedText(scheme.signedText());
		row.setHeaderValue(scheme.headerValue());
		row.setSecret(stored);
		row.setUpdatedAt(OffsetDateTime.now());
		this.db.insertInto(SIGNATURE_SETTINGS)
			.set(row)
			.onConflict(SIGNATURE_SETTINGS.ENDPOINT_ID)
			.doUpdate()
			.set(row)
			.execute();
		return new SavedSignature(scheme, made);
	}

	Optional<Signing> signing(UUID endpointId) {
		return this.db.selectFrom(SIGNATURE_SETTINGS)
			.where(SIGNATURE_SETTINGS.ENDPOINT_ID.eq(endpointId))
			.fetchOptional(row -> new Signing(scheme(row),
					row.getSecret() == null ? null : this.box.decrypt(row.getSecret(), signaturePlace(endpointId))));
	}

	public Optional<SignatureScheme> savedScheme(UUID endpointId) {
		return this.db.selectFrom(SIGNATURE_SETTINGS)
			.where(SIGNATURE_SETTINGS.ENDPOINT_ID.eq(endpointId))
			.fetchOptional(AttackSettings::scheme);
	}

	private static SignatureScheme scheme(SignatureSettingsRecord row) {
		return new SignatureScheme(SignatureScheme.Method.valueOf(row.getMethod()), row.getHeader(),
				row.getTimestampHeader(),
				row.getAlgorithm() == null ? null : SignatureScheme.Algorithm.valueOf(row.getAlgorithm()),
				row.getEncoding() == null ? null : SignatureScheme.Encoding.valueOf(row.getEncoding()),
				row.getSignedText(), row.getHeaderValue());
	}

	private static void requireTestSecret(String secret) {
		if (!SECRET.matcher(secret).matches()) {
			throw badRequest("secret must be 8 to 500 plain characters without spaces");
		}
		if (LIVE_KEY.matcher(secret).find()) {
			throw badRequest("This looks like a live key. Use a test secret, or let the service make one");
		}
	}

	private static String signaturePlace(UUID endpointId) {
		return "signature:" + endpointId;
	}

	private static ResponseStatusException badRequest(String message) {
		return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
	}

}
