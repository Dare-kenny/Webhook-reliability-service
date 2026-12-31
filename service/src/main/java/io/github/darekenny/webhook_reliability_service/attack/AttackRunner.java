package io.github.darekenny.webhook_reliability_service.attack;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import io.github.darekenny.webhook_reliability_service.account.RandomText;
import io.github.darekenny.webhook_reliability_service.attack.AttackRuns.Outcome;
import io.github.darekenny.webhook_reliability_service.attack.AttackRuns.Request;
import io.github.darekenny.webhook_reliability_service.attack.AttackRuns.Result;
import io.github.darekenny.webhook_reliability_service.monitoring.Metrics;
import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import io.github.darekenny.webhook_reliability_service.outbound.SafeHttpClient;
import io.github.darekenny.webhook_reliability_service.ownership.Ownership;
import io.github.darekenny.webhook_reliability_service.ownership.ProofMethod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Sends the difficult webhooks and judges the result. Each test has its own payment reference, so none affects
 * another. Nothing here uses the delivery queue, which would retry it. */
@Component
class AttackRunner {

	private static final Logger log = LoggerFactory.getLogger(AttackRunner.class);

	private static final int PARALLEL_COPIES = 5;

	private static final Duration LATE_BY = Duration.ofHours(24);

	private final SafeHttpClient http;

	private final Ownership ownership;

	private final CreditCheck credits;

	private final AttackRuns runs;

	private final Metrics metrics;

	AttackRunner(SafeHttpClient http, Ownership ownership, CreditCheck credits, AttackRuns runs,
			Metrics metrics) {
		this.http = http;
		this.ownership = ownership;
		this.credits = credits;
		this.runs = runs;
		this.metrics = metrics;
		metrics.countTests(Outcome.class);
	}

	/** {@code check} and {@code earlier} may be null. */
	record Job(UUID runId, URI target, ProofMethod proof, String verificationCode,
			AttackSettings.Signing signing, CreditCheck.Target check, SampleWebhook event, SampleWebhook earlier, int creditsAfterBoth) {
	}

	private interface Attack {

		Verdict run(Job job) throws InterruptedException;

	}

	private record Named(String name, Attack attack) {
	}

	private record Verdict(Outcome outcome, String reason, Integer expected, Integer found, List<Request> requests) {

		static Verdict skipped(String reason) {
			return new Verdict(Outcome.SKIPPED, reason, null, null, List.of());
		}

	}

	/** Normal is first: a handler that rejects everything would otherwise pass every forged test. */
	private final List<Named> attacks = List.of(new Named("NORMAL", this::normal),
			new Named("DUPLICATE_IN_TURN", this::duplicateInTurn),
			new Named("DUPLICATE_AT_ONCE", this::duplicateAtOnce),
			new Named("FORGED_WRONG_SECRET", this::forgedWrongSecret),
			new Named("FORGED_NO_SIGNATURE", this::forgedNoSignature),
			new Named("FORGED_CHANGED_BODY", this::forgedChangedBody), new Named("LATE", this::late),
			new Named("WRONG_ORDER", this::wrongOrder));

	void run(Job job) {
		try {
			this.runs.close(job.runId(), runAll(job));
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		catch (RuntimeException ex) {
			log.error("Attack run {} failed", job.runId(), ex);
			this.runs.close(job.runId(), "Something went wrong in this service. Start a new run");
		}
	}

	/** Returns why it stopped early, or null. */
	private String runAll(Job job) throws InterruptedException {
		// Checked again for every run, because a domain can change hands after it was verified.
		Optional<String> problem = this.ownership.findProblem(job.proof(), job.target(), job.verificationCode());
		if (problem.isEmpty() && job.check() != null) {
			problem = this.credits.findProblem(job.check());
		}
		if (problem.isPresent()) {
			return problem.get();
		}
		boolean stopped = false;
		for (int i = 0; i < this.attacks.size(); i++) {
			Named attack = this.attacks.get(i);
			Verdict verdict = stopped ? Verdict.skipped("The normal webhook failed, so this result would mean nothing")
					: attack.attack().run(job);
			this.runs.save(job.runId(), i + 1, new Result(attack.name(), verdict.outcome(), verdict.reason(),
					verdict.expected(), verdict.found(), verdict.requests()));
			this.metrics.tested(verdict.outcome());
			stopped |= i == 0 && verdict.outcome() == Outcome.FAILED;
		}
		return stopped ? "The normal webhook failed. Fix that first" : null;
	}

	private Verdict normal(Job job) throws InterruptedException {
		String reference = TestReference.next();
		Request request = send(job, reference, signed(job, job.event(), job.event().fresh(reference)));
		if (!accepted(request)) {
			return notAccepted(request, "Check that your test server uses the secret from the signature settings");
		}
		return judge(job, reference, List.of(request), 1, "Even one webhook is credited more than once");
	}

	private Verdict duplicateInTurn(Job job) throws InterruptedException {
		String reference = TestReference.next();
		Webhook webhook = signed(job, job.event(), job.event().fresh(reference));
		List<Request> requests = List.of(send(job, reference, webhook), send(job, reference, webhook));
		return judge(job, reference, requests, 1, "Save which payments were credited, and skip the ones already done");
	}

	private Verdict duplicateAtOnce(Job job) throws InterruptedException {
		String reference = TestReference.next();
		Webhook webhook = signed(job, job.event(), job.event().fresh(reference));
		CountDownLatch go = new CountDownLatch(1);
		Callable<Request> copy = () -> {
			go.await();
			return send(job, reference, webhook);
		};
		List<Request> requests = new ArrayList<>();
		try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Request>> sent = new ArrayList<>();
			for (int i = 0; i < PARALLEL_COPIES; i++) {
				sent.add(threads.submit(copy));
			}
			go.countDown();
			for (Future<Request> request : sent) {
				requests.add(request.get());
			}
		}
		catch (ExecutionException ex) {
			throw new IllegalStateException(ex.getCause());
		}
		return judge(job, reference, requests, 1,
				"Checking first and crediting second is not enough. Make the reference unique in your database");
	}

	private Verdict forgedWrongSecret(Job job) throws InterruptedException {
		if (unsigned(job)) {
			return Verdict.skipped("The signature settings say that your provider does not sign webhooks");
		}
		String reference = TestReference.next();
		byte[] body = job.event().fresh(reference);
		return forged(job, reference, signed(job, job.event(), body, "wrong_" + RandomText.ofBytes(32)),
				"Compare the signature with one computed from your own secret");
	}

	private Verdict forgedNoSignature(Job job) throws InterruptedException {
		if (unsigned(job)) {
			return Verdict.skipped("The signature settings say that your provider does not sign webhooks");
		}
		String reference = TestReference.next();
		Webhook webhook = signed(job, job.event(), job.event().fresh(reference));
		webhook.headers().remove(job.signing().scheme().header());
		return forged(job, reference, webhook, "Reject a webhook when the signature header is missing");
	}

	private Verdict forgedChangedBody(Job job) throws InterruptedException {
		if (job.signing().scheme().method() != SignatureScheme.Method.HMAC) {
			return Verdict.skipped("Only an HMAC signature covers the body. "
					+ "With other methods a changed body cannot be noticed");
		}
		String reference = TestReference.next();
		byte[] body = job.event().fresh(reference);
		Optional<byte[]> changed = job.event().withLargerAmount(body);
		if (changed.isEmpty()) {
			return Verdict.skipped("To run this test, choose an amount field (amountPath) that holds a number");
		}
		Webhook webhook = new Webhook(signed(job, job.event(), body).headers(), changed.get());
		return forged(job, reference, webhook, "Compute the signature from the exact bytes that arrived");
	}

	private Verdict late(Job job) throws InterruptedException {
		String reference = TestReference.next();
		Optional<byte[]> body = job.event().dated(reference, LATE_BY);
		if (body.isEmpty()) {
			return Verdict.skipped("To run this test, choose a date field (datePath). "
					+ "ISO dates and Unix times are understood");
		}
		Request request = send(job, reference, signed(job, job.event(), body.get()));
		if (!accepted(request)) {
			return notAccepted(request, "Providers retry for days, so an old event can still be a real payment");
		}
		return judge(job, reference, List.of(request), 1, "A late webhook must be credited once, like any other");
	}

	private Verdict wrongOrder(Job job) throws InterruptedException {
		if (job.earlier() == null) {
			return Verdict.skipped("To run this test, add the webhook that should have come first (earlierEvent)");
		}
		String reference = TestReference.next();
		List<Request> requests = List.of(
				send(job, reference, signed(job, job.event(), job.event().fresh(reference))),
				send(job, reference, signed(job, job.earlier(), job.earlier().fresh(reference))));
		return judge(job, reference, requests, job.creditsAfterBoth(),
				"Do not let an earlier event undo or repeat what a later one did");
	}

	private Verdict forged(Job job, String reference, Webhook webhook, String hint) throws InterruptedException {
		Request request = send(job, reference, webhook);
		if (job.check() != null) {
			return judge(job, reference, List.of(request), 0, hint);
		}
		Integer status = request.statusCode();
		if (status != null && status >= 400 && status < 500) {
			return new Verdict(Outcome.PASSED, "Rejected with " + status, 0, null, List.of(request));
		}
		// Some handlers answer 200 and ignore it, so this alone does not prove a mistake.
		return checkYourself(reference, 0, List.of(request), describe(request) + " to a forged webhook. ");
	}

	/** Decides by the number of credits, which is what matters, and not by the replies. */
	private Verdict judge(Job job, String reference, List<Request> requests, int expected, String hint)
			throws InterruptedException {
		if (job.check() == null) {
			return checkYourself(reference, expected, requests, "");
		}
		CreditCheck.Reading reading = this.credits.watch(job.check(), reference, expected);
		if (reading.problem() != null) {
			return checkYourself(reference, expected, requests, reading.problem() + ". ");
		}
		int found = reading.credits();
		if (found == expected) {
			return new Verdict(Outcome.PASSED, "Credited " + times(found) + ", as expected", expected, found, requests);
		}
		String reason = "Credited " + times(found) + ", expected " + times(expected) + ". ";
		reason += (found > expected) ? hint : "A payment was lost, or took too long to be credited";
		return new Verdict(Outcome.FAILED, reason, expected, found, requests);
	}

	private static Verdict checkYourself(String reference, int expected, List<Request> requests, String why) {
		return new Verdict(Outcome.CHECK_YOURSELF, why + "Look up " + reference + " on your server. It should be credited "
				+ times(expected), expected, null, requests);
	}

	private static Verdict notAccepted(Request request, String hint) {
		return new Verdict(Outcome.FAILED, describe(request) + " to a correct webhook. " + hint, 1, null,
				List.of(request));
	}

	private static String describe(Request request) {
		return request.error() != null ? "Your server gave no reply (" + request.error() + ")"
				: "Your server answered " + request.statusCode();
	}

	private static String times(int count) {
		return count == 1 ? "once" : count + " times";
	}

	private static boolean accepted(Request request) {
		return new CallResult(request.statusCode(), request.error(), null).succeeded();
	}

	private static boolean unsigned(Job job) {
		return job.signing().scheme().method() == SignatureScheme.Method.NONE;
	}

	private record Webhook(Map<String, String> headers, byte[] body) {
	}

	private static Webhook signed(Job job, SampleWebhook sample, byte[] body) {
		return signed(job, sample, body, job.signing().secret());
	}

	private static Webhook signed(Job job, SampleWebhook sample, byte[] body, String secret) {
		Map<String, String> headers = sample.headers();
		headers.putAll(job.signing().scheme().sign(body, secret, Instant.now()));
		return new Webhook(headers, body);
	}

	private Request send(Job job, String reference, Webhook webhook) {
		OffsetDateTime sentAt = OffsetDateTime.now();
		long start = System.nanoTime();
		CallResult result = this.http.send("POST", job.target(), webhook.headers(), webhook.body());
		int millis = (int) Duration.ofNanos(System.nanoTime() - start).toMillis();
		return new Request(reference, sentAt, millis, result.statusCode(), result.error(), result.responseSnippet());
	}

}
