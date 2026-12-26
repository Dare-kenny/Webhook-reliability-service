package io.github.darekenny.webhook_reliability_service.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.jooq.DSLContext;
import org.springframework.stereotype.Service;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.API_KEYS;

@Service
public class ApiKeys {

	/** The fixed start lets secret scanners recognise a key that was committed by mistake. */
	private static final String PREFIX = "wrs_";

	private final DSLContext db;

	ApiKeys(DSLContext db) {
		this.db = db;
	}

	public record ApiKey(UUID id, String name, String hint, OffsetDateTime createdAt) {
	}

	/** The only time the full key exists outside the user's hands. */
	public record NewApiKey(UUID id, String name, String key) {
	}

	public NewApiKey create(UUID userId, String name) {
		String key = PREFIX + RandomText.ofBytes(32);
		UUID id = UUID.randomUUID();
		this.db.insertInto(API_KEYS)
			.set(API_KEYS.ID, id)
			.set(API_KEYS.USER_ID, userId)
			.set(API_KEYS.NAME, name)
			.set(API_KEYS.HINT, key.substring(0, PREFIX.length() + 4))
			.set(API_KEYS.KEY_HASH, hash(key))
			.execute();
		return new NewApiKey(id, name, key);
	}

	public List<ApiKey> active(UUID userId) {
		return this.db.select(API_KEYS.ID, API_KEYS.NAME, API_KEYS.HINT, API_KEYS.CREATED_AT)
			.from(API_KEYS)
			.where(API_KEYS.USER_ID.eq(userId))
			.and(API_KEYS.REVOKED_AT.isNull())
			.orderBy(API_KEYS.CREATED_AT)
			.fetchInto(ApiKey.class);
	}

	/** Returns false when this user has no such active key. */
	public boolean revoke(UUID userId, UUID keyId) {
		return this.db.update(API_KEYS)
			.set(API_KEYS.REVOKED_AT, OffsetDateTime.now())
			.where(API_KEYS.ID.eq(keyId))
			.and(API_KEYS.USER_ID.eq(userId))
			.and(API_KEYS.REVOKED_AT.isNull())
			.execute() == 1;
	}

	public Optional<UUID> findUser(String key) {
		return this.db.select(API_KEYS.USER_ID)
			.from(API_KEYS)
			.where(API_KEYS.KEY_HASH.eq(hash(key)))
			.and(API_KEYS.REVOKED_AT.isNull())
			.fetchOptional(API_KEYS.USER_ID);
	}

	/**
	 * A fast hash is right here. Slow ones like bcrypt protect short passwords that can be guessed,
	 * and a key is 256 random bits.
	 */
	private static String hash(String key) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex); // Every Java runtime has SHA-256.
		}
	}

}
