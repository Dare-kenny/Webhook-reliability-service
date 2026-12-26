package io.github.darekenny.webhook_reliability_service.delivery;

/** Either a status code (the server replied) or an error (it did not). */
record DeliveryResult(Integer statusCode, String error, String responseSnippet) {

	static DeliveryResult reply(int statusCode, String snippet) {
		return new DeliveryResult(statusCode, null, snippet);
	}

	static DeliveryResult failed(String error) {
		return new DeliveryResult(null, error, null);
	}

	/** Only 2xx counts, as with payment providers. A redirect is a failure. */
	boolean succeeded() {
		return this.statusCode != null && this.statusCode >= 200 && this.statusCode < 300;
	}

}
