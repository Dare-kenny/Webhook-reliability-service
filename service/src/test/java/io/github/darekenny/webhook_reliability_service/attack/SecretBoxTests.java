package io.github.darekenny.webhook_reliability_service.attack;

import java.time.Duration;
import java.util.Base64;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretBoxTests {

	private final SecretBox box = box(1);

	@Test
	void givesBackWhatWasStored() {
		byte[] stored = this.box.encrypt("s3cret-é", "signature:1");
		assertThat(this.box.decrypt(stored, "signature:1")).isEqualTo("s3cret-é");
		assertThat(this.box.encrypt("s3cret-é", "signature:1")).as("a new nonce every time").isNotEqualTo(stored);
	}

	@Test
	void refusesAChangedOrMovedValueAndAnotherKey() {
		byte[] stored = this.box.encrypt("secret", "signature:1");
		assertThatThrownBy(() -> this.box.decrypt(stored, "signature:2")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> box(2).decrypt(stored, "signature:1")).isInstanceOf(IllegalStateException.class);
		stored[stored.length - 1] ^= 1;
		assertThatThrownBy(() -> this.box.decrypt(stored, "signature:1")).isInstanceOf(IllegalStateException.class);
	}

	private static SecretBox box(int fill) {
		byte[] key = new byte[32];
		java.util.Arrays.fill(key, (byte) fill);
		return new SecretBox(new WebhookProperties("unused", "unused", Base64.getEncoder().encodeToString(key), "unused", null,
				new WebhookProperties.Attacks(Duration.ZERO, 1), null));
	}

}
