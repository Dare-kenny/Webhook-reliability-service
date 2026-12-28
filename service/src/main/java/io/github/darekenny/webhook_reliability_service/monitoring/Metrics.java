package io.github.darekenny.webhook_reliability_service.monitoring;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/** Every number the charts use, in one place, to show that none of them names a user, an address or a key.
 * Counters start at zero, because a chart cannot show a rise from nothing. */
@Component
public class Metrics {

	private static final String RECEIVED = "webhooks.received";

	private static final String TESTS = "webhooks.tests";

	/** Around the times that matter: a quick handler, a slow one, and the 15 second limit. */
	private static final Duration[] BUCKETS = { Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250),
			Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(2500), Duration.ofSeconds(5),
			Duration.ofSeconds(10), Duration.ofSeconds(15) };

	private final MeterRegistry registry;

	private final AtomicInteger sending = new AtomicInteger();

	private final Timer succeeded;

	private final Timer refused;

	private final Timer noAnswer;

	Metrics(MeterRegistry registry, WebhookProperties properties) {
		this.registry = registry;
		this.succeeded = attempts("succeeded");
		this.refused = attempts("refused");
		this.noAnswer = attempts("no_answer");
		Gauge.builder("webhooks.slots.used", this.sending, AtomicInteger::get).register(registry);
		Gauge.builder("webhooks.slots.limit", () -> properties.delivery().concurrency()).register(registry);
	}

	public <E extends Enum<E>> void countReceived(Class<E> outcomes) {
		startAtZero(RECEIVED, outcomes);
	}

	public void received(Enum<?> outcome) {
		this.registry.counter(RECEIVED, "outcome", outcome.name()).increment();
	}

	public <E extends Enum<E>> void countTests(Class<E> outcomes) {
		startAtZero(TESTS, outcomes);
	}

	public void tested(Enum<?> outcome) {
		this.registry.counter(TESTS, "outcome", outcome.name()).increment();
	}

	/** Times one delivery attempt and counts it as in progress meanwhile. */
	public CallResult sending(Supplier<CallResult> send) {
		this.sending.incrementAndGet();
		long start = System.nanoTime();
		try {
			CallResult result = send.get();
			Timer timer = result.succeeded() ? this.succeeded : (result.statusCode() != null) ? this.refused : this.noAnswer;
			timer.record(Duration.ofNanos(System.nanoTime() - start));
			return result;
		}
		finally {
			this.sending.decrementAndGet();
		}
	}

	/** Worked out only when Prometheus asks, so it costs nothing online, where nobody asks. */
	public <S> void watch(String name, S source, ToDoubleFunction<S> value) {
		Gauge.builder("webhooks." + name, source, value).register(this.registry);
	}

	private <E extends Enum<E>> void startAtZero(String name, Class<E> outcomes) {
		for (E outcome : outcomes.getEnumConstants()) {
			this.registry.counter(name, "outcome", outcome.name());
		}
	}

	private Timer attempts(String result) {
		return Timer.builder("webhooks.attempts")
			.tag("result", result)
			.serviceLevelObjectives(BUCKETS)
			.register(this.registry);
	}

}
