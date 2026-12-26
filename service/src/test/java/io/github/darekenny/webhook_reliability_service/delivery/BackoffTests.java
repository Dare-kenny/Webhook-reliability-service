package io.github.darekenny.webhook_reliability_service.delivery;

import java.time.Duration;

import org.junit.jupiter.api.RepeatedTest;

import static org.assertj.core.api.Assertions.assertThat;

class BackoffTests {

	private final Backoff backoff = new Backoff(Duration.ofSeconds(10), Duration.ofHours(1));

	@RepeatedTest(50)
	void triplesWithJitterUpToTheLimit() {
		assertThat(this.backoff.after(1)).isBetween(Duration.ofSeconds(8), Duration.ofSeconds(12));
		assertThat(this.backoff.after(3)).isBetween(Duration.ofSeconds(72), Duration.ofSeconds(108));
		assertThat(this.backoff.after(500)).isBetween(Duration.ofMinutes(48), Duration.ofMinutes(72));
	}

}
