package io.github.darekenny.webhook_reliability_service.config;

import java.time.Duration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("webhooks")
public record WebhookProperties(
		@NotNull @Size(min = 16) String ingestToken,
		@NotNull @Size(min = 16) String ingestKeySecret,
		@NotBlank String secretsKey,
		@NotBlank String receiveUrl,
		@NotNull @Valid Attacks attacks,
		@NotNull @Valid Delivery delivery) {

	public record Attacks(@NotNull Duration creditWait, @Min(1) int runsPerDay) {
	}

	public record Delivery(
			@Min(1) int concurrency,
			@Min(1) int concurrencyPerUser,
			@Min(1) int maxAttempts,
			@NotNull Duration baseDelay,
			@NotNull Duration maxDelay,
			@NotNull Duration connectTimeout,
			@NotNull Duration requestTimeout,
			@NotNull Duration lease,
			@NotNull Duration maxIdle,
			boolean allowPrivateTargets) {

		@AssertTrue(message = "lease must be longer than request-timeout")
		public boolean isLeaseLongEnough() {
			return lease.compareTo(requestTimeout) > 0;
		}
	}

}
