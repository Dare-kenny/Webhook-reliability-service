package io.github.darekenny.webhook_reliability_service.delivery;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import io.github.darekenny.webhook_reliability_service.monitoring.Metrics;
import io.github.darekenny.webhook_reliability_service.outbound.CallResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** One thread claims due deliveries and gives each its own virtual thread. It claims only as many as it has free
 * slots, so other workers can take the rest. */
@Component
class Dispatcher implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);

	private static final Duration PAUSE_AFTER_ERROR = Duration.ofSeconds(5);

	private final DeliveryQueue queue;

	private final DeliveryClient client;

	private final Metrics metrics;

	private final WebhookProperties.Delivery settings;

	private final Semaphore slots;

	private volatile boolean running;

	private Thread loop;

	Dispatcher(DeliveryQueue queue, DeliveryClient client, Metrics metrics, WebhookProperties properties) {
		this.queue = queue;
		this.client = client;
		this.metrics = metrics;
		this.settings = properties.delivery();
		this.slots = new Semaphore(this.settings.concurrency());
	}

	@Override
	public void start() {
		this.running = true;
		this.loop = Thread.ofPlatform().name("dispatcher").start(this::run);
	}

	/** Stops claiming, then gives calls in progress time to finish. Anything left is reclaimed later. */
	@Override
	public void stop() {
		this.running = false;
		this.queue.signal();
		try {
			this.loop.join(PAUSE_AFTER_ERROR.plusSeconds(1));
			long wait = this.settings.requestTimeout().toMillis() + 1000;
			if (this.slots.tryAcquire(this.settings.concurrency(), wait, TimeUnit.MILLISECONDS)) {
				this.slots.release(this.settings.concurrency()); // Spring may start this again.
			}
			else {
				log.warn("Stopped with deliveries in progress. They will be retried when their lease ends.");
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	@Override
	public boolean isRunning() {
		return this.running;
	}

	private void run() {
		while (this.running) {
			try {
				if (!dispatchDue()) {
					this.queue.awaitSignal(this.queue.untilNextDue());
				}
			}
			catch (InterruptedException ex) {
				return;
			}
			catch (RuntimeException ex) {
				// Usually the database waking up. The loop must outlive it or deliveries stop silently.
				log.error("Could not read the delivery queue, trying again soon", ex);
				pause();
			}
		}
	}

	/** Returns false when nothing was due. */
	private boolean dispatchDue() throws InterruptedException {
		this.slots.acquire();
		int free = 1 + this.slots.drainPermits();
		List<DeliveryQueue.Job> jobs = List.of();
		try {
			if (this.running) {
				jobs = this.queue.claim(free);
			}
		}
		finally {
			this.slots.release(free - jobs.size());
		}
		for (DeliveryQueue.Job job : jobs) {
			Thread.ofVirtual().name("delivery-" + job.deliveryId()).start(() -> deliver(job));
		}
		return !jobs.isEmpty();
	}

	private void deliver(DeliveryQueue.Job job) {
		try {
			CallResult result = this.metrics.sending(() -> this.client.send(job));
			this.queue.finish(job, result);
			log.info("Delivery {} attempt {}: {}", job.deliveryId(), job.attemptNumber(),
					result.error() != null ? result.error() : result.statusCode());
		}
		catch (RuntimeException ex) {
			// The result is lost but the event is not: the lease runs out and it is tried again.
			log.error("Could not save the result of delivery {}", job.deliveryId(), ex);
		}
		finally {
			this.slots.release();
			this.queue.signal(); // A retry may now be due sooner than the dispatcher planned to wake.
		}
	}

	private void pause() {
		try {
			Thread.sleep(PAUSE_AFTER_ERROR);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
