package io.github.darekenny.webhook_reliability_service.delivery;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Waits three times longer after each failure, up to a limit. The random 20% either way stops
 * events that failed together from all retrying at the same moment.
 */
record Backoff(Duration base, Duration max) {

	Duration after(int failedAttempts) {
		double millis = Math.min(this.base.toMillis() * Math.pow(3, failedAttempts - 1), this.max.toMillis());
		return Duration.ofMillis(Math.round(millis * ThreadLocalRandom.current().nextDouble(0.8, 1.2)));
	}

}
