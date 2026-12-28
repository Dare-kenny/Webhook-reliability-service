package io.github.darekenny.webhook_reliability_service.attack;

import java.net.URI;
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

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.CHECK_SETTINGS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.SIGNATURE_SETTINGS;

/** Saves how an endpoint is signed and checked. Callers make sure the endpoint is the user's own. */
@Service
public class AttackSettings {

	private static final Pattern SECRET = Pattern.compile("[\\x21-\\x7e]{8,500}");

	private static final Pattern LIVE_KEY = Pattern.compile("(^|[_-])live[_-]", Pattern.CASE_INSENSITIVE);

	private final DSLContext db;

	private final SecretBox box;

	private final CreditCheck credits;

	AttackSettings(DSLContext db, SecretBox box, CreditCheck credits) {
		this.db = db;
		this.box = box;
		this.credits = credits;
	}

	record Signing(SignatureScheme scheme, String secret) {
	}

	/** {@code secret} is set only when the service has just made it. It is never shown again. */
	public record SavedSignature(SignatureScheme settings, String secret) {
	}

	/** {@code problem} is empty when the check endpoint gave a correct answer. */
	public record SavedCheck(String url, String secret, String problem) {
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

	/**
	 * Saves first and tests second. The developer cannot put the secret on their server before they
	 * have it, so the first test normally reports a problem.
	 */
	public SavedCheck saveCheck(UUID endpointId, URI target, String url, boolean newSecret) {
		URI check = requireSameServer(target, url);
		byte[] current = this.db.select(CHECK_SETTINGS.SECRET)
			.from(CHECK_SETTINGS)
			.where(CHECK_SETTINGS.ENDPOINT_ID.eq(endpointId))
			.fetchOne(CHECK_SETTINGS.SECRET);
		boolean keep = current != null && !newSecret;
		String secret = keep ? this.box.decrypt(current, checkPlace(endpointId))
				: "wrs_check_secret_" + RandomText.ofBytes(32);
		byte[] stored = keep ? current : this.box.encrypt(secret, checkPlace(endpointId));
		this.db.insertInto(CHECK_SETTINGS)
			.set(CHECK_SETTINGS.ENDPOINT_ID, endpointId)
			.set(CHECK_SETTINGS.URL, check.toString())
			.set(CHECK_SETTINGS.SECRET, stored)
			.onConflict(CHECK_SETTINGS.ENDPOINT_ID)
			.doUpdate()
			.set(CHECK_SETTINGS.URL, check.toString())
			.set(CHECK_SETTINGS.SECRET, stored)
			.set(CHECK_SETTINGS.UPDATED_AT, OffsetDateTime.now())
			.execute();
		String problem = this.credits.findProblem(new CreditCheck.Target(check, secret)).orElse(null);
		return new SavedCheck(check.toString(), keep ? null : secret, problem);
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

	public Optional<String> savedCheckUrl(UUID endpointId) {
		return this.db.select(CHECK_SETTINGS.URL)
			.from(CHECK_SETTINGS)
			.where(CHECK_SETTINGS.ENDPOINT_ID.eq(endpointId))
			.fetchOptional(CHECK_SETTINGS.URL);
	}

	Optional<CreditCheck.Target> check(UUID endpointId) {
		return this.db.selectFrom(CHECK_SETTINGS)
			.where(CHECK_SETTINGS.ENDPOINT_ID.eq(endpointId))
			.fetchOptional(row -> new CreditCheck.Target(URI.create(row.getUrl()),
					this.box.decrypt(row.getSecret(), checkPlace(endpointId))));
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

	/** Ownership was proved for one server only, so nothing may be sent to a different one. */
	private static URI requireSameServer(URI target, String url) {
		try {
			URI check = URI.create(url);
			if (check.getHost() != null && check.getUserInfo() == null && check.getFragment() == null
					&& target.getScheme().equalsIgnoreCase(check.getScheme())
					&& target.getHost().equalsIgnoreCase(check.getHost()) && port(target) == port(check)) {
				return check;
			}
		}
		catch (IllegalArgumentException ex) {
			// Falls through to the same 400.
		}
		throw badRequest("url must be on the same server as the endpoint, with the same scheme, host and port");
	}

	private static int port(URI uri) {
		if (uri.getPort() != -1) {
			return uri.getPort();
		}
		return uri.getScheme().equalsIgnoreCase("https") ? 443 : 80;
	}

	private static String signaturePlace(UUID endpointId) {
		return "signature:" + endpointId;
	}

	private static String checkPlace(UUID endpointId) {
		return "check:" + endpointId;
	}

	private static ResponseStatusException badRequest(String message) {
		return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
	}

}
