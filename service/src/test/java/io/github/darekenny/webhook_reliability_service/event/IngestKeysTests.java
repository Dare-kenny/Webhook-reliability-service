package io.github.darekenny.webhook_reliability_service.event;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IngestKeysTests {

	private final IngestKeys keys = new IngestKeys(
			new WebhookProperties("unused", "test-ingest-key-secret-0123456789", "unused", "unused", null, null, null));

	/** The Worker's tests accept this same key, which proves that both sides agree. */
	@Test
	void signsTheWayTheWorkerChecks() {
		byte[] bytes = new byte[16];
		for (int i = 0; i < bytes.length; i++) {
			bytes[i] = (byte) i;
		}
		assertThat(this.keys.sign(bytes)).isEqualTo("AAECAwQFBgcICQoLDA0OD5quG6JBXz1W");
	}

	@Test
	void everyKeyIsNewAndFitsTheAddress() {
		assertThat(this.keys.create()).matches("[A-Za-z0-9_-]{32}").isNotEqualTo(this.keys.create());
	}

}
