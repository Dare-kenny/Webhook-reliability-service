package io.github.darekenny.webhook_reliability_service.ownership;

import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.github.darekenny.webhook_reliability_service.outbound.OwnershipCheck;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ENDPOINTS;

/** Everything about proving that a server belongs to a user. */
@Component
public class Ownership {

	/** The other proofs are looked up again before each run. This one needs the user, so it runs out instead. */
	private static final Duration GITHUB_LASTS = Duration.ofDays(30);

	private final DSLContext db;

	private final OwnershipCheck file;

	private final DnsProof dns;

	private final GithubProof github;

	Ownership(DSLContext db, OwnershipCheck file, DnsProof dns, GithubProof github) {
		this.db = db;
		this.file = file;
		this.dns = dns;
		this.github = github;
	}

	/** The ways that can work for this server, easiest first. */
	public List<ProofMethod> options(URI target) {
		List<ProofMethod> options = new ArrayList<>();
		if (this.github.supports(target.getHost())) {
			options.add(ProofMethod.GITHUB);
		}
		if (this.dns.supports(target.getHost()) && !GithubProof.isHosted(target.getHost())) {
			options.add(ProofMethod.DNS);
		}
		options.add(ProofMethod.FILE);
		return options;
	}

	/** Empty when the proof is there. Otherwise says what went wrong, for the user to read. */
	public Optional<String> findProblem(ProofMethod method, URI target, String code) {
		return switch (method) {
			case FILE -> this.file.findProblem(target, code);
			case DNS -> this.dns.findProblem(target, code);
			case GITHUB -> Optional.empty(); // See ranOut.
		};
	}

	public static boolean ranOut(ProofMethod method, OffsetDateTime verifiedAt) {
		return method == ProofMethod.GITHUB && verifiedAt != null
				&& verifiedAt.isBefore(OffsetDateTime.now().minus(GITHUB_LASTS));
	}

	public void save(UUID userId, UUID endpointId, ProofMethod method) {
		this.db.update(ENDPOINTS)
			.set(ENDPOINTS.VERIFIED_AT, OffsetDateTime.now())
			.set(ENDPOINTS.PROOF_METHOD, method.name())
			.where(ENDPOINTS.ID.eq(endpointId))
			.and(ENDPOINTS.USER_ID.eq(userId))
			.execute();
	}

}
