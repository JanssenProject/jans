/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

import org.apache.commons.dbcp2.ConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A circuit breaker for the creation of physical connections in one SQL pool.
 * After a failed attempt, new attempts are rejected without calling the database
 * for a pause of about 1, 2, 4 and at most 5 seconds; after each pause a single
 * attempt (the probe) tests whether the database is back.
 *
 * <p>Borrowing an idle pooled connection does not pass through this factory, so
 * existing connections stay usable while the breaker is open. The breaker does not
 * replace JDBC timeouts: an attempt that never returns is not a failure, so
 * driver properties such as <code>loginTimeout</code> and <code>socketTimeout</code>
 * are still needed. No JDBC work is done under the state lock.</p>
 *
 * <p>When the pool validates new connections (on borrow or on create), a new
 * connection counts as successful only after the pool's check passes (the
 * validation query, or <code>isValid</code> when there is none), bounded by
 * <code>validationTimeoutSeconds</code>; a proxy can accept the login while the
 * database behind it is down.</p>
 */
final class CircuitBreakerConnectionFactory implements ConnectionFactory {
	// Default logger; the instance logger "log" can be replaced for tests
	private static final Logger DEFAULT_LOG = LoggerFactory.getLogger(CircuitBreakerConnectionFactory.class);

	private static final long BASE_DELAY_MILLIS = 1000;
	private static final long MAX_DELAY_MILLIS = 5000;
	// A probe that never reports back must not keep the breaker open forever
	private static final long PROBE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
	private static final int DELAY_GROWTH_FACTOR = 2;
	private static final int JITTER_DIVISOR = 10;
	private static final String CONNECTION_FAILURE_SQL_STATE = "08001";
	private static final String CREATION_FAILED = "Database connection creation failed";
	private static final String NO_CONNECTION = "Database connection creation returned no connection";
	private static final String VALIDATION_FAILED = "New database connection failed validation";

	private final ConnectionFactory delegate;
	private final boolean validateNewConnections;
	private final String validationQuery;
	private final int validationTimeoutSeconds;
	private final LongSupplier nanoTime;
	private final LongUnaryOperator jitter;
	private final Logger log;

	private boolean open;
	private boolean probing;
	private long probeStartedAt;
	private long generation;
	private long retryAt;
	private long delayMillis = BASE_DELAY_MILLIS;
	private long suppressedAttempts;

	/** Creates a breaker that does not validate new connections. */
	CircuitBreakerConnectionFactory(ConnectionFactory delegate) {
		this(delegate, false, null, 0);
	}

	/**
	 * Creates a breaker that validates every new connection with the pool's check, bounded by validationTimeoutSeconds.
	 *
	 * @param delegate the factory that opens the connections
	 * @param validationQuery the pool's validation query; null or empty uses Connection.isValid
	 * @param validationTimeoutSeconds query timeout or isValid timeout, 0 = none
	 */
	CircuitBreakerConnectionFactory(ConnectionFactory delegate, String validationQuery,
			int validationTimeoutSeconds) {
		this(delegate, true, validationQuery, validationTimeoutSeconds);
	}

	private CircuitBreakerConnectionFactory(ConnectionFactory delegate, boolean validateNewConnections,
			String validationQuery, int validationTimeoutSeconds) {
		this(delegate, validateNewConnections, validationQuery, validationTimeoutSeconds, System::nanoTime,
				CircuitBreakerConnectionFactory::productionJitter, DEFAULT_LOG);
	}

	/**
	 * For tests: fake clock, fixed jitter and logger.
	 *
	 * @param nanoTime the clock, in nanoseconds
	 * @param jitter returns the random part of a pause, given the pause in milliseconds
	 * @param log the logger that receives the breaker messages
	 */
	CircuitBreakerConnectionFactory(ConnectionFactory delegate, boolean validateNewConnections,
			String validationQuery, int validationTimeoutSeconds, LongSupplier nanoTime,
			LongUnaryOperator jitter, Logger log) {
		this.delegate = delegate;
		this.validateNewConnections = validateNewConnections;
		this.validationQuery = validationQuery;
		this.validationTimeoutSeconds = validationTimeoutSeconds;
		this.nanoTime = nanoTime;
		this.jitter = jitter;
		this.log = log;
	}

	/** Random part of a pause, 0 to 10% of it, subtracted so that pools do not retry together. */
	static long productionJitter(long delayMillis) {
		return ThreadLocalRandom.current().nextLong(delayMillis / JITTER_DIVISOR + 1);
	}

	@Override
	public Connection createConnection() throws SQLException {
		final long attemptGeneration;
		synchronized (this) {
			if (open) {
				long now = nanoTime.getAsLong();
				// System.nanoTime values are compared by their difference, which stays correct when the counter overflows
				boolean probeActive = probing && now - probeStartedAt - PROBE_TIMEOUT_NANOS < 0;
				if (probeActive || now - retryAt < 0) {
					suppressedAttempts++;
					throw new CircuitOpenException();
				}
				probing = true;
				probeStartedAt = now;
				// A generation of its own makes the late result of an abandoned probe stale
				generation++;
			}
			attemptGeneration = generation;
		}

		Connection connection;
		try {
			connection = delegate.createConnection();
		} catch (SQLException ex) {
			recordFailure(attemptGeneration, CREATION_FAILED, ex);
			// Every failed login is a connection failure, whatever SQLState the driver reports; the cause keeps it
			throw new SQLTransientConnectionException(CREATION_FAILED, CONNECTION_FAILURE_SQL_STATE, ex);
		} catch (RuntimeException | Error ex) {
			recordFailure(attemptGeneration, CREATION_FAILED, ex);
			throw ex;
		}

		if (connection == null) {
			recordFailure(attemptGeneration, NO_CONNECTION, null);
			throw new SQLTransientConnectionException(NO_CONNECTION, CONNECTION_FAILURE_SQL_STATE);
		}

		if (validateNewConnections) {
			validateOrReject(connection, attemptGeneration);
		}

		recordSuccess(attemptGeneration);
		return connection;
	}

	private void validateOrReject(Connection connection, long attemptGeneration) throws SQLException {
		try {
			validate(connection);
		} catch (SQLException | RuntimeException ex) {
			reject(connection, attemptGeneration, ex);
			throw new SQLTransientConnectionException(VALIDATION_FAILED, CONNECTION_FAILURE_SQL_STATE, ex);
		} catch (Error ex) {
			reject(connection, attemptGeneration, ex);
			throw ex;
		}
	}

	/** Runs the pool's check (the validation query, or isValid when there is none), bounded by validationTimeoutSeconds. */
	private void validate(Connection connection) throws SQLException {
		if (validationQuery == null || validationQuery.isEmpty()) {
			if (!connection.isValid(validationTimeoutSeconds)) {
				throw new SQLException("isValid() returned false");
			}
			return;
		}
		try (PreparedStatement statement = connection.prepareStatement(validationQuery)) {
			if (validationTimeoutSeconds > 0) {
				statement.setQueryTimeout(validationTimeoutSeconds);
			}
			try (ResultSet result = statement.executeQuery()) {
				if (!result.next()) {
					throw new SQLException("Validation query returned no row");
				}
			}
		}
	}

	private void reject(Connection connection, long attemptGeneration, Throwable cause) {
		recordFailure(attemptGeneration, VALIDATION_FAILED, cause);
		closeQuietly(connection);
	}

	private static void closeQuietly(Connection connection) {
		try {
			connection.close();
		} catch (SQLException | RuntimeException ex) {
			// the connection is discarded anyway
		}
	}

	private synchronized void recordSuccess(long attemptGeneration) {
		// A success already in flight when another attempt failed must
		// not close the breaker or release its probe.
		if (attemptGeneration == generation && open) {
			open = false;
			probing = false;
			generation++;
			delayMillis = BASE_DELAY_MILLIS;
			log.info("Database connection creation recovered; suppressed {} attempts", suppressedAttempts);
			suppressedAttempts = 0;
		}
	}

	private synchronized void recordFailure(long attemptGeneration, String reason, Throwable cause) {
		if (attemptGeneration == generation) {
			boolean wasOpen = open;
			// Subtracting the jitter keeps the pause below the cap and still spreads pools at the cap
			long pause = delayMillis - jitter.applyAsLong(delayMillis);
			retryAt = nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(pause);
			open = true;
			probing = false;
			generation++;
			delayMillis = Math.min(MAX_DELAY_MILLIS, delayMillis * DELAY_GROWTH_FACTOR);
			if (!wasOpen) {
				// Never log driver exception messages: they may contain credentials
				log.warn("{}; pausing new connections for {} ms (cause: {}, SQLState: {})", reason, pause,
						cause == null ? "none" : cause.getClass().getName(), sqlStateOf(cause));
			}
		}
	}

	private static String sqlStateOf(Throwable cause) {
		for (Throwable current = cause; current != null; current = current.getCause()) {
			if (current instanceof SQLException) {
				String sqlState = ((SQLException) current).getSQLState();
				return sqlState == null ? "none" : sqlState;
			}
		}
		return "none";
	}

	/** Rejections are expected during an outage; do not construct a stack trace per request. */
	private static final class CircuitOpenException extends SQLTransientConnectionException {
		private static final long serialVersionUID = 1L;

		CircuitOpenException() {
			super("Database connection attempts paused after a connection failure", CONNECTION_FAILURE_SQL_STATE);
		}

		@Override
		public synchronized Throwable fillInStackTrace() {
			return this;
		}
	}
}
