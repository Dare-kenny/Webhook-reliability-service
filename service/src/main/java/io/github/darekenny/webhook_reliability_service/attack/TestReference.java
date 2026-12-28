package io.github.darekenny.webhook_reliability_service.attack;

import java.util.UUID;

/** Payment references for tests. The fixed start lets a test server recognise and clean them up. */
final class TestReference {

	private TestReference() {
	}

	static String next() {
		return "wrs_test_" + UUID.randomUUID().toString().replace("-", "");
	}

}
