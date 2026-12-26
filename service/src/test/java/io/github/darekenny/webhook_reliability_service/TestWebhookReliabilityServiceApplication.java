package io.github.darekenny.webhook_reliability_service;

import org.springframework.boot.SpringApplication;

public class TestWebhookReliabilityServiceApplication {

	public static void main(String[] args) {
		SpringApplication.from(WebhookReliabilityServiceApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
