package io.github.darekenny.webhook_reliability_service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class WebhookReliabilityServiceApplication {

	public static void main(String[] args) {
		SpringApplication.run(WebhookReliabilityServiceApplication.class, args);
	}

}
