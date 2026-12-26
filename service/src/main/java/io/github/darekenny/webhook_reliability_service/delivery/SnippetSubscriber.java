package io.github.darekenny.webhook_reliability_service.delivery;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Keeps the first few bytes of a reply and hangs up, so a huge response cannot fill memory. */
class SnippetSubscriber implements HttpResponse.BodySubscriber<String> {

	private final int limit;

	private final ByteArrayOutputStream kept = new ByteArrayOutputStream();

	private final CompletableFuture<String> result = new CompletableFuture<>();

	private Flow.Subscription subscription;

	SnippetSubscriber(int limit) {
		this.limit = limit;
	}

	@Override
	public CompletionStage<String> getBody() {
		return this.result;
	}

	@Override
	public void onSubscribe(Flow.Subscription subscription) {
		this.subscription = subscription;
		subscription.request(Long.MAX_VALUE);
	}

	@Override
	public void onNext(List<ByteBuffer> buffers) {
		for (ByteBuffer buffer : buffers) {
			byte[] part = new byte[Math.min(buffer.remaining(), this.limit - this.kept.size())];
			buffer.get(part);
			this.kept.writeBytes(part);
		}
		if (this.kept.size() >= this.limit) {
			this.subscription.cancel();
			onComplete();
		}
	}

	@Override
	public void onError(Throwable error) {
		this.result.completeExceptionally(error);
	}

	@Override
	public void onComplete() {
		// Postgres text cannot hold a NUL character, so one in a reply would make the save fail.
		this.result.complete(this.kept.toString(StandardCharsets.UTF_8).replace("\0", ""));
	}

}
