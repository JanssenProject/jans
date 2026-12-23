/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.retention;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;

import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.trace.model.RetentionCandidate;
import io.jans.lock.service.trace.model.RetentionOutcome;
import io.jans.lock.service.trace.store.TraceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Evidence retention (LOCK-16, LOCK-31): removes the assertion text and the derived token, index and
 * policy keys of every record received more than the configured retention ago, and keeps the row as a
 * tombstone with its identity, execution pair, chain position, content digest, receipt data and flags.
 * Receipt rows are never touched. Tombstones are kept forever.
 *
 * <p>The age is {@code received_at}, Lock's own clock, so a producer cannot move it. The retention is
 * {@code evidenceRetentionTestSeconds} when it is set (test stands only, logged as a {@code WARN} at each
 * run), otherwise {@code evidenceRetentionDays}; {@code 0} or less disables the job.
 *
 * <p>Every replica runs the job. Each removal is a compare-and-swap on the record version, conditional on
 * the record still being due, so two replicas never clear a row twice and a concurrent flag update is
 * never lost. One run reads pages of at most {@value #BATCH_LIMIT} due records, oldest first, and works
 * through each page in store order. It stops after {@value #RUN_BUDGET_MS} ms.
 *
 * <p>A row that fails keeps its scan key and stays in the due range. The scan therefore pages with a
 * keyset cursor, the (scan key, record key) of the last row attempted, also inside a group of rows that
 * share one millisecond, so failed rows never hide the healthy rows behind them. When a run ends on the
 * budget, the cursor is kept in this instance and the next run resumes right after it, so a prefix of
 * slow or failing rows cannot take every run. The cursor is cleared when a run reaches the end of the due
 * range (an empty or a short page); the next run then starts at the oldest row again and tries the rows
 * that failed in the earlier pass once more. A row is attempted at most once per pass. The cursor is
 * held per node in memory: a restart or a disabled job loses it, and the scan starts at the oldest row.
 * A run that starts while another run of the same instance is still working returns at once.
 * The logs never carry record content.
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class TraceEvidenceRetention {

	public static final int BATCH_LIMIT = 500;

	public static final long RUN_BUDGET_MS = 60_000L;

	private static final long DAY_MS = 86_400_000L;

	@Inject
	private Logger log;

	@Inject
	private AppConfiguration appConfiguration;

	@Inject
	private TraceStore store;

	private Clock clock = Clock.systemUTC();

	private volatile String shorterThanSearchWarned;

	private final AtomicBoolean running = new AtomicBoolean();

	private final AtomicReference<RetentionCandidate> resumeCursor = new AtomicReference<>();

	/**
	 * Runs one pass of the job.
	 *
	 * @return how many records this call turned into tombstones; {@code 0} when retention is disabled
	 */
	public int pruneExpiredEvidence() {
		TraceConfiguration config = appConfiguration.getTraceConfiguration();
		long retentionMs = effectiveRetentionMs(config);
		if (retentionMs <= 0) {
			resumeCursor.set(null);
			return 0;
		}
		if (!running.compareAndSet(false, true)) {
			return 0;
		}
		try {
			return runPass(config, retentionMs);
		} finally {
			running.set(false);
		}
	}

	private int runPass(TraceConfiguration config, long retentionMs) {
		if (config.getEvidenceRetentionTestSeconds() > 0) {
			log.warn("TRACE evidence retention uses evidenceRetentionTestSeconds={}: for test stands only, it replaces evidenceRetentionDays",
					config.getEvidenceRetentionTestSeconds());
		}
		warnIfShorterThanSearchRetention(config, retentionMs);

		long startMs = clock.millis();
		long cutoffMs = startMs - retentionMs;
		long deadlineMs = startMs + RUN_BUDGET_MS;
		Set<String> failedKeys = new HashSet<>();
		RetentionCandidate cursor = resumeCursor.get();
		int removed = 0;
		int skipped = 0;
		RuntimeException firstFailure = null;
		boolean budgetExhausted = false;
		try {
			while (!budgetExhausted) {
				List<RetentionCandidate> page = store.findRecordsForRetention(cutoffMs, cursor, BATCH_LIMIT);
				if (page.isEmpty()) {
					cursor = null;
					break;
				}
				for (RetentionCandidate candidate : page) {
					if (clock.millis() > deadlineMs) {
						budgetExhausted = true;
						break;
					}
					cursor = candidate;
					try {
						RetentionOutcome outcome = store.removeRecordContent(candidate.getRecordKey(), cutoffMs,
								clock.millis());
						if (outcome == RetentionOutcome.REMOVED) {
							removed++;
						} else {
							skipped++;
						}
					} catch (RuntimeException ex) {
						failedKeys.add(candidate.getRecordKey());
						if (firstFailure == null) {
							firstFailure = ex;
						}
					}
				}
				if (!budgetExhausted && page.size() < BATCH_LIMIT) {
					cursor = null;
					break;
				}
			}
		} finally {
			resumeCursor.set(cursor);
		}

		if (removed > 0 || skipped > 0 || !failedKeys.isEmpty()) {
			log.info("TRACE evidence retention: removed={}, skipped={}, failed={}, cutoff_ms={}, budget_exhausted={}",
					removed, skipped, failedKeys.size(), cutoffMs, budgetExhausted);
		}
		if (firstFailure != null) {
			log.warn("TRACE evidence retention: {} records failed, first failure follows", failedKeys.size(),
					firstFailure);
		}
		return removed;
	}

	/**
	 * @return the retention in milliseconds, {@code 0} when evidence retention is disabled
	 */
	static long effectiveRetentionMs(TraceConfiguration config) {
		int testSeconds = config.getEvidenceRetentionTestSeconds();
		if (testSeconds > 0) {
			return testSeconds * 1000L;
		}
		int days = config.getEvidenceRetentionDays();
		return days > 0 ? days * DAY_MS : 0L;
	}

	private void warnIfShorterThanSearchRetention(TraceConfiguration config, long retentionMs) {
		int searchDays = config.getInvestigationSearchRetentionDays();
		if (retentionMs >= searchDays * DAY_MS) {
			return;
		}
		String value = retentionMs + "/" + searchDays;
		if (value.equals(shorterThanSearchWarned)) {
			return;
		}
		shorterThanSearchWarned = value;
		log.warn("TRACE evidence retention ({} s) is shorter than investigationSearchRetentionDays ({}): records older than the evidence retention are not returned by the investigation queries and their links show removed/retention",
				retentionMs / 1000L, searchDays);
	}

}
