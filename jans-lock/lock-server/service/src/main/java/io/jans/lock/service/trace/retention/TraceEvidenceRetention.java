/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.retention;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * range (an empty or a short page); the next run then starts at the oldest row again.
 *
 * <p>Under a backlog that ends every run on the budget the cursor may take long to wrap around, so this
 * instance also remembers the rows that failed, at most {@value #BATCH_LIMIT}, in the order they failed.
 * Each run retries them first, in that order, for at most {@value #RETRY_BUDGET_MS} ms
 * ({@value #RETRY_SHARE_PERCENT} percent of the run budget); the rest of the budget goes to the cursor
 * scan. A row that fails again moves to the end of the list, and a row that was not reached keeps its
 * place, so the same rows do not take the share every run. A row leaves the list when its removal
 * returns without an exception, whatever the outcome. A row is attempted at most once per run. A failure
 * beyond the cap is not remembered: that row waits until the cursor wraps around. The cursor and the list
 * are held per node in memory: a restart or a disabled job loses them, and the scan starts at the oldest
 * row. A run that starts while another run of the same instance is still working returns at once.
 * The logs never carry record content.
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class TraceEvidenceRetention {

	public static final int BATCH_LIMIT = 500;

	public static final long RUN_BUDGET_MS = 60_000L;

	public static final int RETRY_SHARE_PERCENT = 25;

	public static final long RETRY_BUDGET_MS = RUN_BUDGET_MS * RETRY_SHARE_PERCENT / 100;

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

	private final Map<String, RetentionCandidate> failedRows = new LinkedHashMap<>();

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
			synchronized (failedRows) {
				failedRows.clear();
			}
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
		Pass pass = new Pass(cutoffMs);
		Set<String> retried = new HashSet<>();
		List<RetentionCandidate> retry;
		synchronized (failedRows) {
			retry = new ArrayList<>(failedRows.values());
		}
		long retryDeadlineMs = startMs + RETRY_BUDGET_MS;
		for (RetentionCandidate candidate : retry) {
			if (clock.millis() > retryDeadlineMs) {
				break;
			}
			retried.add(candidate.getRecordKey());
			pass.attempt(candidate);
		}

		RetentionCandidate cursor = resumeCursor.get();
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
					if (!retried.contains(candidate.getRecordKey())) {
						pass.attempt(candidate);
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

		if (pass.removed > 0 || pass.skipped > 0 || !pass.failedKeys.isEmpty()) {
			log.info("TRACE evidence retention: removed={}, skipped={}, failed={}, cutoff_ms={}, budget_exhausted={}",
					pass.removed, pass.skipped, pass.failedKeys.size(), cutoffMs, budgetExhausted);
		}
		if (pass.firstFailure != null) {
			log.warn("TRACE evidence retention: {} records failed, first failure follows", pass.failedKeys.size(),
					pass.firstFailure);
		}
		return pass.removed;
	}

	/**
	 * @return how many failed rows this instance remembers for the next run; for tests
	 */
	int pendingRetryCount() {
		synchronized (failedRows) {
			return failedRows.size();
		}
	}

	private final class Pass {

		private final long cutoffMs;

		private final Set<String> failedKeys = new HashSet<>();

		private int removed;

		private int skipped;

		private RuntimeException firstFailure;

		Pass(long cutoffMs) {
			this.cutoffMs = cutoffMs;
		}

		void attempt(RetentionCandidate candidate) {
			String key = candidate.getRecordKey();
			try {
				RetentionOutcome outcome = store.removeRecordContent(key, cutoffMs, clock.millis());
				if (outcome == RetentionOutcome.REMOVED) {
					removed++;
				} else {
					skipped++;
				}
				synchronized (failedRows) {
					failedRows.remove(key);
				}
			} catch (RuntimeException ex) {
				failedKeys.add(key);
				if (firstFailure == null) {
					firstFailure = ex;
				}
				synchronized (failedRows) {
					failedRows.remove(key);
					if (failedRows.size() < BATCH_LIMIT) {
						failedRows.put(key, candidate);
					}
				}
			}
		}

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
