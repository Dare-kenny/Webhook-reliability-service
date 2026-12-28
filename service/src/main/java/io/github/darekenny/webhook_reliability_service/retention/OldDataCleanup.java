package io.github.darekenny.webhook_reliability_service.retention;

import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.ATTACK_RUNS;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.DELIVERIES;
import static io.github.darekenny.webhook_reliability_service.jooq.Tables.EVENTS;

/** Deletes old webhooks and test reports, because the free database is small. */
@Component
class OldDataCleanup {

	/** The dashboard tells users this number, so change it there too. */
	static final int KEPT_DAYS = 30;

	/** Each group is its own short transaction, so a restart in the middle loses little work. */
	static final int GROUP = 500;

	private static final Logger log = LoggerFactory.getLogger(OldDataCleanup.class);

	private final DSLContext db;

	OldDataCleanup(DSLContext db) {
		this.db = db;
	}

	/**
	 * A minute after each start, so that waiting webhooks go first, then daily if the service stays up.
	 * Render stops it when it is quiet, so a fixed time of day could be missed every day.
	 */
	@Scheduled(initialDelay = 1, fixedDelay = 24 * 60, timeUnit = TimeUnit.MINUTES)
	void deleteOldData() {
		OffsetDateTime limit = OffsetDateTime.now().minusDays(KEPT_DAYS);
		int events = inGroups(() -> deleteEvents(limit));
		int runs = inGroups(() -> deleteRuns(limit));
		if (events + runs > 0) {
			log.info("Deleted {} webhooks and {} test reports older than {} days", events, runs, KEPT_DAYS);
		}
	}

	/** Deliveries go with their event. An event that is still being delivered waits for a later cleanup. */
	private int deleteEvents(OffsetDateTime limit) {
		return this.db.deleteFrom(EVENTS)
			.where(EVENTS.ID.in(DSL.select(EVENTS.ID)
				.from(EVENTS)
				.where(EVENTS.STORED_AT.lt(limit))
				.andNotExists(DSL.selectOne()
					.from(DELIVERIES)
					.where(DELIVERIES.EVENT_ID.eq(EVENTS.ID))
					.and(DELIVERIES.STATUS.in("PENDING", "DELIVERING")))
				.limit(GROUP)))
			.execute();
	}

	private int deleteRuns(OffsetDateTime limit) {
		return this.db.deleteFrom(ATTACK_RUNS)
			.where(ATTACK_RUNS.ID
				.in(DSL.select(ATTACK_RUNS.ID).from(ATTACK_RUNS).where(ATTACK_RUNS.STARTED_AT.lt(limit)).limit(GROUP)))
			.execute();
	}

	private static int inGroups(IntSupplier delete) {
		int total = 0;
		int deleted;
		do {
			deleted = delete.getAsInt();
			total += deleted;
		}
		while (deleted == GROUP);
		return total;
	}

}
