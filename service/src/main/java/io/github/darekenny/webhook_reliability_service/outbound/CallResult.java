package io.github.darekenny.webhook_reliability_service.outbound;

/** Either a status code (the server replied) or an error (it did not). */
public record CallResult(Integer statusCode, String error, String responseSnippet) {

	public static CallResult reply(int statusCode, String snippet) {
		return new CallResult(statusCode, null, snippet);
	}

	public static CallResult failed(String error) {
		return new CallResult(null, error, null);
	}

	/** Only 2xx counts, as with payment providers. A redirect is a failure. */
	public boolean succeeded() {
		return this.statusCode != null && this.statusCode >= 200 && this.statusCode < 300;
	}

}
