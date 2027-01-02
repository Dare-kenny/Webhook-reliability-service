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
import java.util.stream.Stream;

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

/** Sends the difficult webhooks and judges the result. Nothing here uses the delivery queue, which would
 * retry them. */
@Component
class AttackRunner {

	private static final Logger log = LoggerFactory.getLogger(AttackRunner.class);

	private static final int PARALLEL_COPIES = 5;

	private static final String CHECK_SECRET = "Check that the test secret is the one your server uses. If your provider "
			+ "is not on our list, describe how it signs webhooks";

	private static final Duration LATE_BY = Duration.ofHours(24);

	private final SafeHttpClient http;

	private final Ownership ownership;

	private final AttackRuns runs;

	private final Metrics metrics;

	AttackRunner(SafeHttpClient http, Ownership ownership, AttackRuns runs,
			Metrics metrics) {
		this.http = http;
		this.ownership = ownership;
		this.runs = runs;
		this.metrics = metrics;
		metrics.countTests(Outcome.class);
	}

	/** {@code earlier} may be null. */
	record Job(UUID runId, URI target, ProofMethod proof, String verificationCode,
			AttackSettings.Signing signing, SampleWebhook event, SampleWebhook earlier, int creditsAfterBoth,
			boolean keepReference) {
	}

	private interface Attack {

		Verdict run(Job job) throws InterruptedException;

	}

	private record Named(String name, Attack attack) {
	}

	private record Verdict(Outcome outcome, String reason, String fix, Integer expected,
			List<Request> requests) {

		static Verdict skipped(String reason) {
			return new Verdict(Outcome.SKIPPED, reason, null, null, List.of());
		}

	}

	private final List<Named> forgeries = List.of(new Named("FORGED_WRONG_SECRET", this::forgedWrongSecret),
			new Named("FORGED_NO_SIGNATURE", this::forgedNoSignature),
			new Named("FORGED_CHANGED_BODY", this::forgedChangedBody));

	/** Each has its own new payment. Normal is first: a server that refuses everything would pass every fake. */
	private final List<Named> withNewPayments = join(
			List.of(new Named("NORMAL", this::normal), new Named("DUPLICATE_IN_TURN", this::duplicateInTurn),
					new Named("DUPLICATE_AT_ONCE", this::duplicateAtOnce)),
			this.forgeries, List.of(new Named("LATE", this::late), new Named("WRONG_ORDER", this::wrongOrder)));

	/** A real payment works only once, so the copies go first. Sent earlier, it would already be remembered. */
	private final List<Named> withRealPayment = join(List.of(new Named("DUPLICATE_AT_ONCE", this::duplicateAtOnce)),
			this.forgeries, Stream.of("NORMAL", "DUPLICATE_IN_TURN", "LATE", "WRONG_ORDER")
				.map(name -> new Named(name, job -> Verdict.skipped(
						"This needs another payment, because your real one was used for the five copies")))
				.toList());

	@SafeVarargs
	private static List<Named> join(List<Named>... parts) {
		return Stream.of(parts).flatMap(List::stream).toList();
	}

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
		if (problem.isPresent()) {
			return problem.get();
		}
		boolean stopped = false;
		List<Named> attacks = job.keepReference() ? this.withRealPayment : this.withNewPayments;
		for (int i = 0; i < attacks.size(); i++) {
			Named attack = attacks.get(i);
			Verdict verdict = stopped ? Verdict.skipped("Your server refused a correct webhook, so this would mean nothing")
					: attack.attack().run(job);
			this.runs.save(job.runId(), i + 1, new Result(attack.name(), verdict.outcome(), verdict.reason(),
					verdict.fix(), verdict.expected(), verdict.requests()));
			this.metrics.tested(verdict.outcome());
			stopped |= i == 0 && verdict.outcome() == Outcome.FAILED;
		}
		return stopped ? "Your server did not accept a correct webhook. Fix that first" : null;
	}

	private Verdict normal(Job job) {
		String reference = TestReference.next();
		Request request = send(job, reference, signed(job, job.event(), job.event().fresh(reference)));
		if (!accepted(request)) {
			return notAccepted(List.of(request), CHECK_SECRET);
		}
		return checkYourself(reference, 1, List.of(request), "",
				"Find what credits the same webhook more than once");
	}

	private Verdict duplicateInTurn(Job job) {
		String reference = TestReference.next();
		Webhook webhook = signed(job, job.event(), job.event().fresh(reference));
		List<Request> requests = List.of(send(job, reference, webhook), send(job, reference, webhook));
		return checkYourself(reference, 1, requests, "",
				"Save which payments were credited, and skip the ones already done");
	}

	private Verdict duplicateAtOnce(Job job) throws InterruptedException {
		String reference = job.keepReference() ? job.event().reference() : TestReference.next();
		Webhook webhook = signed(job, job.event(),
				job.keepReference() ? job.event().unchanged() : job.event().fresh(reference));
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
		if (requests.stream().noneMatch(AttackRunner::accepted)) {
			return notAccepted(requests, CHECK_SECRET);
		}
		return checkYourself(reference, 1, requests, "",
				"Checking first and crediting second is not enough. Make the reference unique in your database");
	}

	private Verdict forgedWrongSecret(Job job) {
		if (unsigned(job)) {
			return Verdict.skipped("You said that your provider does not sign webhooks");
		}
		String reference = TestReference.next();
		byte[] body = job.event().fresh(reference);
		return forged(job, reference, signed(job, job.event(), body, "wrong_" + RandomText.ofBytes(32)),
				"Compare the signature with one computed from your own secret");
	}

	private Verdict forgedNoSignature(Job job) {
		if (unsigned(job)) {
			return Verdict.skipped("You said that your provider does not sign webhooks");
		}
		String reference = TestReference.next();
		Webhook webhook = signed(job, job.event(), job.event().fresh(reference));
		job.signing().scheme().signatureHeaders().forEach(webhook.headers()::remove);
		return forged(job, reference, webhook, "Reject a webhook when the signature header is missing");
	}

	private Verdict forgedChangedBody(Job job) {
		SignatureScheme.Method method = job.signing().scheme().method();
		if (method == SignatureScheme.Method.TOKEN || method == SignatureScheme.Method.NONE) {
			return Verdict.skipped("Your provider's signature does not cover the content, so a change cannot be noticed");
		}
		String reference = TestReference.next();
		byte[] body = job.event().fresh(reference);
		Optional<byte[]> changed = job.event().withLargerAmount(body);
		if (changed.isEmpty()) {
			return Verdict.skipped("Choose the amount to run this test. Some webhooks do not have one");
		}
		Webhook webhook = new Webhook(signed(job, job.event(), body).headers(), changed.get());
		return forged(job, reference, webhook, "Compute the signature from the exact bytes that arrived. "
				+ "If your provider sends the same code every time, ask its API how much was paid");
	}

	private Verdict late(Job job) {
		String reference = TestReference.next();
		Optional<byte[]> body = job.event().dated(reference, LATE_BY);
		if (body.isEmpty()) {
			return Verdict.skipped("Choose the date to run this test. ISO dates and Unix times are understood");
		}
		Request request = send(job, reference, signed(job, job.event(), body.get()));
		if (!accepted(request)) {
			return notAccepted(List.of(request), "Providers retry for days, so an old event can still be a real payment");
		}
		return checkYourself(reference, 1, List.of(request), "",
				"A late webhook must be credited once, like any other");
	}

	private Verdict wrongOrder(Job job) {
		if (job.earlier() == null) {
			return Verdict.skipped("Add the webhook that should have come first to run this test");
		}
		String reference = TestReference.next();
		List<Request> requests = List.of(
				send(job, reference, signed(job, job.event(), job.event().fresh(reference))),
				send(job, reference, signed(job, job.earlier(), job.earlier().fresh(reference))));
		return checkYourself(reference, job.creditsAfterBoth(), requests, "",
				"Do not let an earlier event undo or repeat what a later one did");
	}

	private Verdict forged(Job job, String reference, Webhook webhook, String fix) {
		Request request = send(job, reference, webhook);
		Integer status = request.statusCode();
		if (status != null && status >= 400 && status < 500) {
			return new Verdict(Outcome.PASSED, "Your server refused it with " + status, null, 0, List.of(request));
		}
		// Some handlers answer 200 and ignore it, so this alone does not prove a mistake.
		return checkYourself(reference, 0, List.of(request), describe(request) + " to a fake webhook. ", fix);
	}

	/** Only the developer's server knows how often it added the money, and a reply does not say. So this names
	 * the payment to look up. */
	private static Verdict checkYourself(String reference, int expected, List<Request> requests, String why,
			String fix) {
		return new Verdict(Outcome.CHECK_YOURSELF, why + "Look up " + reference + " on your server. The money should "
				+ (expected == 0 ? "not be added" : "be added " + times(expected)), fix, expected, requests);
	}

	private static Verdict notAccepted(List<Request> requests, String fix) {
		return new Verdict(Outcome.FAILED, describe(requests.getFirst()) + " to a correct webhook", fix, 1, requests);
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
