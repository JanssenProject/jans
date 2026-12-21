/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;
import static org.testng.Assert.fail;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongUnaryOperator;

import org.apache.commons.dbcp2.ConnectionFactory;
import org.apache.commons.dbcp2.PoolableConnection;
import org.apache.commons.dbcp2.PoolableConnectionFactory;
import org.apache.commons.dbcp2.PoolingDataSource;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class CircuitBreakerConnectionFactoryTest {
    private static final Logger TEST_LOG = LoggerFactory.getLogger(CircuitBreakerConnectionFactoryTest.class);

    private static final String CONNECTION_EXCEPTION_SQL_STATE = "08001";
    private static final String CREATION_FAILED = "Database connection creation failed";
    private static final String NO_CONNECTION = "Database connection creation returned no connection";
    private static final String VALIDATION_FAILED = "New database connection failed validation";
    private static final String VALIDATION_QUERY = "SELECT 1";
    private static final int VALIDATION_TIMEOUT_SECONDS = 5;

    @Test
    public void failedAttemptPausesNewAttemptsWithoutCallingTheDatabase() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            throw new SQLException("database unavailable", CONNECTION_EXCEPTION_SQL_STATE);
        }, false, null, 0, clock::get, delay -> 0, TEST_LOG);

        failure(factory);
        int attemptsAfterFailure = attempts.get();
        List<SQLException> rejections = new ArrayList<>();
        for (int attempt = 0; attempt < 100; attempt++) {
            rejections.add(failure(factory));
        }

        assertEquals(attemptsAfterFailure, 1);
        assertEquals(attempts.get(), attemptsAfterFailure, "A paused breaker must not call the database");
        for (SQLException rejection : rejections) {
            assertTrue(rejection instanceof SQLTransientConnectionException);
            assertEquals(rejection.getSQLState(), CONNECTION_EXCEPTION_SQL_STATE);
            assertEquals(rejection.getStackTrace().length, 0);
        }
    }

    @DataProvider
    public Object[][] jitterPauses() {
        return new Object[][] {
            { (LongUnaryOperator) delay -> 0, new long[] {1000, 2000, 4000, 5000, 5000} },
            { (LongUnaryOperator) delay -> delay / 10, new long[] {900, 1800, 3600, 4500, 4500} }
        };
    }

    @Test(dataProvider = "jitterPauses")
    public void repeatedFailuresDoubleThePauseUpToFiveSecondsAndJitterOnlyShortensIt(LongUnaryOperator jitter,
            long[] pausesMillis) throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        CircuitBreakerConnectionFactory factory = failingFactory(clock, attempts, jitter, TEST_LOG);

        assertPauses(factory, clock, attempts, pausesMillis);
    }

    @Test(timeOut = 10000)
    public void onlyOneProbeRunsAfterThePause() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch probeStarted = new CountDownLatch(1);
        CountDownLatch finishProbe = new CountDownLatch(1);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
            }
            probeStarted.countDown();
            await(finishProbe);
            return connection();
        }, false, null, 0, clock::get, delay -> 0, TEST_LOG);
        failure(factory);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        ExecutorService workers = Executors.newFixedThreadPool(12);
        try {
            Future<Connection> probe = workers.submit(factory::createConnection);
            assertTrue(probeStarted.await(3, TimeUnit.SECONDS));
            List<Future<SQLException>> rejected = new ArrayList<>();
            for (int caller = 0; caller < 100; caller++) {
                rejected.add(workers.submit(() -> failure(factory)));
            }
            for (Future<SQLException> result : rejected) {
                assertTrue(result.get(3, TimeUnit.SECONDS) instanceof SQLTransientConnectionException);
            }
            assertEquals(attempts.get(), 2, "Only the probe may reach the database");
            finishProbe.countDown();
            probe.get(3, TimeUnit.SECONDS).close();
            factory.createConnection().close();
            assertEquals(attempts.get(), 3);
        } finally {
            finishProbe.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void successfulProbeClosesBreakerAndResetsPauseToOneSecond() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean available = new AtomicBoolean();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            if (!available.get()) {
                throw new SQLException("database unavailable", CONNECTION_EXCEPTION_SQL_STATE);
            }
            return connection();
        }, false, null, 0, clock::get, delay -> 0, TEST_LOG);
        assertPauses(factory, clock, attempts, 1000, 2000, 4000);
        int attemptsBeforeRecovery = attempts.get();

        clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
        available.set(true);
        factory.createConnection().close();
        factory.createConnection().close();

        assertEquals(attempts.get(), attemptsBeforeRecovery + 2, "A closed breaker lets every request through");

        available.set(false);
        failure(factory);
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1000) - 1);
        int attemptsBeforePause = attempts.get();
        failure(factory);
        assertEquals(attempts.get(), attemptsBeforePause, "The pause after recovery starts at one second");
        clock.incrementAndGet();
        available.set(true);
        factory.createConnection().close();
        assertEquals(attempts.get(), attemptsBeforePause + 1);
    }

    @DataProvider
    public Object[][] booleans() {
        return new Object[][] { { true }, { false } };
    }

    @Test(timeOut = 10000, dataProvider = "booleans")
    public void staleResultCannotChangeBreakerOpenedByAnotherAttempt(boolean staleSuccess) throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch finishFirst = new CountDownLatch(1);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            int attempt = attempts.incrementAndGet();
            if (attempt == 1) {
                firstStarted.countDown();
                await(finishFirst);
                if (!staleSuccess) {
                    throw new SQLException("delayed failure", CONNECTION_EXCEPTION_SQL_STATE);
                }
                return connection();
            }
            if (attempt == 2) {
                throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
            }
            return connection();
        }, false, null, 0, clock::get, delay -> 0, TEST_LOG);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = worker.submit(() -> {
                if (staleSuccess) {
                    factory.createConnection().close();
                } else {
                    failure(factory);
                }
                return null;
            });
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            failure(factory);
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
            finishFirst.countDown();
            first.get(3, TimeUnit.SECONDS);

            assertTrue(failure(factory) instanceof SQLTransientConnectionException,
                    "A stale success must not close the breaker");
            assertEquals(attempts.get(), 2);
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
            factory.createConnection().close();
            assertEquals(attempts.get(), 3, "A stale failure must not extend the pause");
        } finally {
            finishFirst.countDown();
            worker.shutdownNow();
        }
    }

    @Test(timeOut = 10000, dataProvider = "booleans")
    public void hungProbeAllowsNextProbeAfterThirtySeconds(boolean hungProbeSucceeds) throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch hungProbeStarted = new CountDownLatch(1);
        CountDownLatch releaseHungProbe = new CountDownLatch(1);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            int attempt = attempts.incrementAndGet();
            if (attempt == 1) {
                throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
            }
            if (attempt == 2) {
                hungProbeStarted.countDown();
                await(releaseHungProbe);
                if (!hungProbeSucceeds) {
                    throw new SQLException("late failure", CONNECTION_EXCEPTION_SQL_STATE);
                }
            }
            return connection();
        }, false, null, 0, clock::get, delay -> 0, TEST_LOG);
        failure(factory);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Connection> hungProbe = worker.submit(factory::createConnection);
            assertTrue(hungProbeStarted.await(3, TimeUnit.SECONDS));

            clock.addAndGet(TimeUnit.SECONDS.toNanos(30) - 1);
            assertTrue(failure(factory) instanceof SQLTransientConnectionException);
            assertEquals(attempts.get(), 2, "The probe is still within its 30 seconds");

            clock.incrementAndGet();
            factory.createConnection().close();
            assertEquals(attempts.get(), 3, "A probe that never reported back must not block recovery");

            releaseHungProbe.countDown();
            if (hungProbeSucceeds) {
                hungProbe.get(3, TimeUnit.SECONDS).close();
            } else {
                expectThrows(ExecutionException.class, () -> hungProbe.get(3, TimeUnit.SECONDS));
            }

            factory.createConnection().close();
            assertEquals(attempts.get(), 4, "A late result of the replaced probe must not pause new attempts");
        } finally {
            releaseHungProbe.countDown();
            worker.shutdownNow();
        }
    }

    @Test(timeOut = 10000)
    public void lateFailureOfAbandonedProbeDoesNotHideRecoveryOfTheReplacementProbe() throws Exception {
        try (ReplacedProbes probes = new ReplacedProbes(false, true)) {
            probes.startBothProbes();

            probes.finish(0);

            assertEquals(probes.log.events("warn").size(), 1, "Still one warning for the outage");
            probes.finish(1);
            assertEquals(probes.log.events("info").size(), 1, "The replacement probe closed the breaker");
            int attemptsAfterRecovery = probes.attempts.get();
            probes.factory.createConnection().close();
            assertEquals(probes.attempts.get(), attemptsAfterRecovery + 1, "A closed breaker lets requests through");

            probes.available.set(false);
            failure(probes.factory);
            int attemptsAfterFailure = probes.attempts.get();
            probes.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1000) - 1);
            failure(probes.factory);
            assertEquals(probes.attempts.get(), attemptsAfterFailure, "The pause must be back at one second");
            probes.clock.incrementAndGet();
            probes.available.set(true);
            probes.factory.createConnection().close();
            assertEquals(probes.attempts.get(), attemptsAfterFailure + 1, "The pause must end after one second");
        }
    }

    @Test(timeOut = 10000)
    public void lateSuccessOfAbandonedProbeDoesNotCloseBreakerWhileReplacementProbeIsInFlight() throws Exception {
        try (ReplacedProbes probes = new ReplacedProbes(true, false)) {
            probes.startBothProbes();

            probes.finish(0);
            probes.finish(1);

            int attemptsBeforeRequest = probes.attempts.get();
            assertTrue(failure(probes.factory) instanceof SQLTransientConnectionException);
            assertEquals(probes.attempts.get(), attemptsBeforeRequest, "The breaker must stay open");
            assertTrue(probes.log.events("info").isEmpty(), "The abandoned probe's success is not a recovery");
        }
    }

    @DataProvider
    public Object[][] failingValidations() {
        SQLException validationFailure = new SQLException("validation failed", CONNECTION_EXCEPTION_SQL_STATE);
        return new Object[][] {
            { (Validation) () -> false, null },
            { (Validation) () -> { throw validationFailure; }, validationFailure }
        };
    }

    @Test(dataProvider = "failingValidations")
    public void newConnectionFailingValidationIsClosedAndOpensBreaker(Validation validation,
            SQLException validationFailure) throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean closed = new AtomicBoolean();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            return connection(validation, closed, new AtomicInteger());
        }, true, null, 0, clock::get, delay -> 0, TEST_LOG);

        SQLException failure = failure(factory);

        assertTrue(failure instanceof SQLTransientConnectionException);
        assertEquals(failure.getSQLState(), CONNECTION_EXCEPTION_SQL_STATE);
        assertTrue(failure.getCause() instanceof SQLException, "The validation failure must be the cause");
        if (validationFailure != null) {
            assertSame(failure.getCause(), validationFailure);
        }
        assertTrue(closed.get(), "A connection that failed validation must be closed");
        failure(factory);
        assertEquals(attempts.get(), 1, "The failed validation must pause new attempts");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        failure(factory);
        assertEquals(attempts.get(), 2);
    }

    @DataProvider
    public Object[][] uncheckedDelegateFailures() {
        return new Object[][] {
            { new IllegalStateException("driver failure") }, { new LinkageError("driver failure") }
        };
    }

    @Test(dataProvider = "uncheckedDelegateFailures")
    public void uncheckedFailureFromDelegateIsRethrownAndOpensBreaker(Throwable delegateFailure) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            throw sneaky(delegateFailure);
        }, false, null, 0, new AtomicLong()::get, delay -> 0, TEST_LOG);

        Throwable thrown = expectThrows(Throwable.class, factory::createConnection);

        assertSame(thrown, delegateFailure);
        assertTrue(failure(factory) instanceof SQLTransientConnectionException);
        assertEquals(attempts.get(), 1, "An unchecked failure of the delegate must pause new attempts");
    }

    @Test(dataProvider = "booleans")
    public void nullFromDelegateOpensBreaker(boolean validate) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            return null;
        }, validate, VALIDATION_QUERY, VALIDATION_TIMEOUT_SECONDS, new AtomicLong()::get, delay -> 0, TEST_LOG);

        SQLException failure = failure(factory);

        assertTrue(failure instanceof SQLTransientConnectionException);
        assertEquals(failure.getSQLState(), CONNECTION_EXCEPTION_SQL_STATE);
        assertTrue(failure(factory) instanceof SQLTransientConnectionException);
        assertEquals(attempts.get(), 1, "A missing connection must pause new attempts");
    }

    @DataProvider
    public Object[][] validationQueries() {
        return new Object[][] { { null }, { VALIDATION_QUERY } };
    }

    @Test(dataProvider = "validationQueries")
    public void runtimeExceptionFromValidationClosesConnectionAndOpensBreaker(String query) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RecordingConnection database = new RecordingConnection();
        IllegalStateException validationFailure = new IllegalStateException("driver failure");
        database.failWith(query, validationFailure);
        CircuitBreakerConnectionFactory factory = validatingFactory(attempts, database, query);

        SQLException failure = failure(factory);

        assertTrue(failure instanceof SQLTransientConnectionException);
        assertEquals(failure.getSQLState(), CONNECTION_EXCEPTION_SQL_STATE);
        assertSame(failure.getCause(), validationFailure);
        assertTrue(database.closed.get(), "A connection that failed validation must be closed");
        assertTrue(failure(factory) instanceof SQLTransientConnectionException);
        assertEquals(attempts.get(), 1, "The failed validation must pause new attempts");
    }

    @Test(dataProvider = "validationQueries")
    public void errorFromValidationClosesConnectionAndOpensBreaker(String query) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RecordingConnection database = new RecordingConnection();
        LinkageError validationFailure = new LinkageError("driver failure");
        database.failWith(query, validationFailure);
        CircuitBreakerConnectionFactory factory = validatingFactory(attempts, database, query);

        LinkageError thrown = expectThrows(LinkageError.class, factory::createConnection);

        assertSame(thrown, validationFailure);
        assertTrue(database.closed.get(), "A connection that failed validation must be closed");
        assertTrue(failure(factory) instanceof SQLTransientConnectionException);
        assertEquals(attempts.get(), 1, "The failed validation must pause new attempts");
    }

    @Test
    public void validationQueryFailureClosesConnectionAndChainsTheCause() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RecordingConnection database = new RecordingConnection();
        SQLException queryFailure = new SQLException("terminated", "57P01");
        database.queryFailure = queryFailure;
        CircuitBreakerConnectionFactory factory = validatingFactory(attempts, database, VALIDATION_QUERY);

        SQLException failure = failure(factory);

        assertTrue(failure instanceof SQLTransientConnectionException);
        assertEquals(failure.getSQLState(), CONNECTION_EXCEPTION_SQL_STATE);
        assertSame(failure.getCause(), queryFailure);
        assertTrue(database.closed.get());
        assertEquals(database.statementsClosed.get(), 1, "The validation statement must be closed");
        assertTrue(failure(factory) instanceof SQLTransientConnectionException);
        assertEquals(attempts.get(), 1);
    }

    @Test
    public void validationQueryWithoutRowFailsValidation() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RecordingConnection database = new RecordingConnection();
        database.hasRow = false;
        CircuitBreakerConnectionFactory factory = validatingFactory(attempts, database, VALIDATION_QUERY);

        SQLException failure = failure(factory);

        assertTrue(failure instanceof SQLTransientConnectionException);
        assertTrue(failure.getCause() instanceof SQLException, "Cause was: " + failure.getCause());
        assertTrue(database.closed.get());
        assertTrue(failure(factory) instanceof SQLTransientConnectionException);
        assertEquals(attempts.get(), 1);
    }

    @Test
    public void validationQueryIsRunWithTheConfiguredTimeout() throws Exception {
        RecordingConnection database = new RecordingConnection();
        CircuitBreakerConnectionFactory factory = validatingFactory(new AtomicInteger(), database, VALIDATION_QUERY);

        Connection created = factory.createConnection();

        assertSame(created, database.connection);
        assertEquals(database.preparedSql, List.of(VALIDATION_QUERY));
        assertEquals(database.queryTimeouts, List.of(VALIDATION_TIMEOUT_SECONDS));
        assertTrue(database.isValidTimeouts.isEmpty(), "The query replaces isValid");
        assertEquals(database.statementsClosed.get(), 1);
        assertEquals(database.resultsClosed.get(), 1);
        assertFalse(database.closed.get());
    }

    @Test
    public void validationQueryWithoutTimeoutSetsNoQueryTimeout() throws Exception {
        RecordingConnection database = new RecordingConnection();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> database.connection, true,
                VALIDATION_QUERY, 0, new AtomicLong()::get, delay -> 0, TEST_LOG);

        factory.createConnection();

        assertEquals(database.preparedSql, List.of(VALIDATION_QUERY));
        assertTrue(database.queryTimeouts.isEmpty(), "A timeout of zero means no limit");
    }

    @DataProvider
    public Object[][] missingQueries() {
        return new Object[][] { { null }, { "" } };
    }

    @Test(dataProvider = "missingQueries")
    public void validationWithoutQueryUsesIsValid(String query) throws Exception {
        RecordingConnection database = new RecordingConnection();
        CircuitBreakerConnectionFactory factory = validatingFactory(new AtomicInteger(), database, query);

        Connection created = factory.createConnection();

        assertSame(created, database.connection);
        assertEquals(database.isValidTimeouts, List.of(VALIDATION_TIMEOUT_SECONDS));
        assertTrue(database.preparedSql.isEmpty(), "Without a query no statement may be prepared");
    }

    @DataProvider
    public Object[][] closeFailures() {
        return new Object[][] {
            { new SQLException("close failed") },
            { new IllegalStateException("close failed") }
        };
    }

    @Test(dataProvider = "closeFailures")
    public void failureToCloseTheRejectedConnectionDoesNotHideTheValidationFailure(Throwable closeFailure)
            throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RecordingConnection database = new RecordingConnection();
        database.valid = false;
        database.closeFailure = closeFailure;
        CircuitBreakerConnectionFactory factory = validatingFactory(attempts, database, null);

        SQLException failure = failure(factory);

        assertTrue(failure instanceof SQLTransientConnectionException);
        assertTrue(failure.getCause() instanceof SQLException, "Cause was: " + failure.getCause());
        assertTrue(database.closed.get());
        assertTrue(failure(factory) instanceof SQLTransientConnectionException);
        assertEquals(attempts.get(), 1);
    }

    @Test
    public void newConnectionPassingValidationIsReturnedWhenValidationIsEnabled() throws Exception {
        AtomicInteger validations = new AtomicInteger();
        AtomicBoolean closed = new AtomicBoolean();
        Connection healthy = connection(() -> true, closed, validations);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> healthy, true, null, 0,
                new AtomicLong()::get, delay -> 0, TEST_LOG);

        Connection created = factory.createConnection();

        assertSame(created, healthy);
        assertEquals(validations.get(), 1);
        assertFalse(closed.get());
    }

    @Test
    public void newConnectionIsNotValidatedWhenValidationIsDisabled() throws Exception {
        AtomicInteger validations = new AtomicInteger();
        AtomicBoolean closed = new AtomicBoolean();
        Connection unvalidated = connection(() -> false, closed, validations);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> unvalidated, false, null, 0,
                new AtomicLong()::get, delay -> 0, TEST_LOG);

        Connection created = factory.createConnection();

        assertSame(created, unvalidated);
        assertEquals(validations.get(), 0, "Login alone counts when validation is disabled");
        assertFalse(closed.get());
    }

    @Test(timeOut = 10000)
    public void pooledConnectionsStayUsableWhileBreakerIsOpen() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean available = new AtomicBoolean(true);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            if (!available.get()) {
                throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
            }
            return connection();
        }, false, null, 0, clock::get, delay -> 0, TEST_LOG);
        PoolableConnectionFactory pooledFactory = new PoolableConnectionFactory(factory, null);
        GenericObjectPool<PoolableConnection> pool = new GenericObjectPool<>(pooledFactory);
        pooledFactory.setPool(pool);
        try (PoolingDataSource<PoolableConnection> dataSource = new PoolingDataSource<>(pool)) {
            Connection existing = dataSource.getConnection();
            available.set(false);
            borrowFailure(dataSource);
            existing.close();

            try (Connection borrowed = dataSource.getConnection()) {
                assertFalse(borrowed.isClosed(), "An open breaker must not block healthy idle connections");
            }

            int attemptsDuringOutage = attempts.get();
            pool.clear();
            assertTrue(borrowFailure(dataSource) instanceof SQLTransientConnectionException);
            assertEquals(attempts.get(), attemptsDuringOutage, "The paused breaker must not call the database");
            available.set(true);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
            try (Connection recovered = dataSource.getConnection()) {
                assertFalse(recovered.isClosed());
            }
        }
    }

    @Test(timeOut = 10000)
    public void idleConnectionFailingValidationDoesNotOpenBreaker() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        List<AtomicBoolean> validFlags = new CopyOnWriteArrayList<>();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            AtomicBoolean valid = new AtomicBoolean(true);
            validFlags.add(valid);
            return connection(valid::get, new AtomicBoolean(), new AtomicInteger());
        }, true, null, 0, new AtomicLong()::get, delay -> 0, TEST_LOG);
        PoolableConnectionFactory pooledFactory = new PoolableConnectionFactory(factory, null);
        GenericObjectPool<PoolableConnection> pool = new GenericObjectPool<>(pooledFactory);
        pool.setTestOnBorrow(true);
        pooledFactory.setPool(pool);
        try (PoolingDataSource<PoolableConnection> dataSource = new PoolingDataSource<>(pool)) {
            dataSource.getConnection().close();
            validFlags.get(0).set(false);

            try (Connection replacement = dataSource.getConnection()) {
                assertFalse(replacement.isClosed());
            }

            assertEquals(attempts.get(), 2, "The failed idle connection is replaced by a new one");
            pool.clear();
            try (Connection next = dataSource.getConnection()) {
                assertFalse(next.isClosed(), "The breaker must be closed: the clock never advanced");
            }
            assertEquals(attempts.get(), 3);
        }
    }

    @DataProvider
    public Object[][] refusedLoginStates() {
        return new Object[][] { { "3D000" }, { "42000" }, { "28P01" }, { null } };
    }

    @Test(dataProvider = "refusedLoginStates")
    public void sqlExceptionFromDelegateIsReportedAsConnectionFailureWithTheOriginalCause(String sqlState)
            throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        SQLException refusal = new SQLException("refused", sqlState);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            throw refusal;
        }, false, null, 0, new AtomicLong()::get, delay -> 0, TEST_LOG);

        SQLException thrown = failure(factory);

        assertTrue(thrown instanceof SQLTransientConnectionException, "Was: " + thrown);
        assertEquals(thrown.getSQLState(), CONNECTION_EXCEPTION_SQL_STATE);
        assertEquals(thrown.getMessage(), CREATION_FAILED);
        assertSame(thrown.getCause(), refusal);
        failure(factory);
        assertEquals(attempts.get(), 1, "The failed login must pause new attempts");
    }

    @DataProvider
    public Object[][] firstFailures() {
        RecordingConnection failingQuery = new RecordingConnection();
        failingQuery.queryFailure = new SQLException("password=hunter2", "57P01");
        return new Object[][] {
            { failing(new SQLException("password=hunter2", "3D000")), false, CREATION_FAILED,
                SQLException.class.getName(), "3D000" },
            { failing(new SQLException("password=hunter2")), false, CREATION_FAILED,
                SQLException.class.getName(), "none" },
            { failing(new IllegalStateException("password=hunter2")), false, CREATION_FAILED,
                IllegalStateException.class.getName(), "none" },
            { failing(new RuntimeException("password=hunter2", new SQLException("password=hunter2", "08S01"))), false,
                CREATION_FAILED, RuntimeException.class.getName(), "08S01" },
            { (ConnectionFactory) () -> null, false, NO_CONNECTION, "none", "none" },
            { (ConnectionFactory) () -> failingQuery.connection, true, VALIDATION_FAILED,
                SQLException.class.getName(), "57P01" }
        };
    }

    @Test(dataProvider = "firstFailures")
    public void firstFailureLogsOneWarningWithClassAndSqlStateOnly(ConnectionFactory delegate, boolean validate,
            String reason, String causeClass, String sqlState) throws Exception {
        RecordingLog log = new RecordingLog();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(delegate, validate,
                VALIDATION_QUERY, VALIDATION_TIMEOUT_SECONDS, new AtomicLong()::get, delay -> 0, log.logger);

        try {
            factory.createConnection();
        } catch (SQLException | RuntimeException ex) {
            // the failure itself is checked by other tests; here only the log matters
        }

        List<LogEvent> warnings = log.events("warn");
        assertEquals(warnings.size(), 1);
        assertEquals(warnings.get(0).arguments, List.of(reason, 1000L, causeClass, sqlState));
        for (Object argument : warnings.get(0).arguments) {
            assertFalse(argument instanceof Throwable, "No exception object: no stack trace");
            assertFalse(String.valueOf(argument).contains("hunter2"));
        }
        assertFalse(warnings.get(0).format.contains("hunter2"));
        assertEquals(log.events.size(), 1, "Nothing else may be logged");
    }

    @Test
    public void warningReportsThePauseAfterJitter() {
        RecordingLog log = new RecordingLog();
        CircuitBreakerConnectionFactory factory = failingFactory(new AtomicLong(), new AtomicInteger(), delay -> delay / 10,
                log.logger);

        failure(factory);

        List<LogEvent> warnings = log.events("warn");
        assertEquals(warnings.size(), 1);
        assertEquals(warnings.get(0).arguments.get(1), 900L, "The logged pause is the pause actually applied");
    }

    @Test
    public void repeatedFailuresDuringOneOutageLogOneWarning() {
        AtomicLong clock = new AtomicLong();
        AtomicInteger attempts = new AtomicInteger();
        RecordingLog log = new RecordingLog();
        CircuitBreakerConnectionFactory factory = failingFactory(clock, attempts, delay -> 0, log.logger);

        failure(factory);
        for (int rejection = 0; rejection < 10; rejection++) {
            failure(factory);
        }
        for (long pause : new long[] {1000, 2000, 4000}) {
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(pause));
            failure(factory);
        }

        assertEquals(attempts.get(), 4, "The first failure and three failed probes reach the database");
        assertEquals(log.events("warn").size(), 1, "One line per outage, not per failure");
        assertTrue(log.events("info").isEmpty());
        assertEquals(log.events.size(), 1, "Nothing else may be logged");
    }

    @Test
    public void recoveryLogsTheSuppressedCountOnce() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicBoolean available = new AtomicBoolean();
        RecordingLog log = new RecordingLog();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            if (!available.get()) {
                throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
            }
            return connection();
        }, false, null, 0, clock::get, delay -> 0, log.logger);
        failure(factory);
        for (int rejection = 0; rejection < 4; rejection++) {
            failure(factory);
        }
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        available.set(true);

        factory.createConnection().close();
        factory.createConnection().close();

        assertEquals(log.events("info").size(), 1, "Recovery is logged once");
        assertEquals(log.events("info").get(0).arguments, List.of(4L));

        available.set(false);
        failure(factory);
        for (int rejection = 0; rejection < 2; rejection++) {
            failure(factory);
        }
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        available.set(true);
        factory.createConnection().close();

        assertEquals(log.events("info").size(), 2);
        assertEquals(log.events("info").get(1).arguments, List.of(2L), "The count restarts with each outage");
        assertEquals(log.events("warn").size(), 2, "One warning per outage");
        assertEquals(log.events.size(), 4, "Nothing else may be logged");
    }

    @Test
    public void successWhileClosedLogsNothing() throws Exception {
        RecordingLog log = new RecordingLog();
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> connection(), false, null, 0,
                new AtomicLong()::get, delay -> 0, log.logger);

        factory.createConnection().close();
        factory.createConnection().close();

        assertTrue(log.events.isEmpty(), "Nothing happened that an operator needs to know");
    }

    @Test(timeOut = 10000)
    public void successWhileClosedDoesNotHideAConcurrentFailure() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch finishFirst = new CountDownLatch(1);
        CircuitBreakerConnectionFactory factory = new CircuitBreakerConnectionFactory(() -> {
            if (attempts.incrementAndGet() == 1) {
                firstStarted.countDown();
                await(finishFirst);
                throw new SQLException("delayed failure", CONNECTION_EXCEPTION_SQL_STATE);
            }
            return connection();
        }, false, null, 0, new AtomicLong()::get, delay -> 0, TEST_LOG);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<SQLException> first = worker.submit(() -> failure(factory));
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            factory.createConnection().close();
            finishFirst.countDown();
            first.get(3, TimeUnit.SECONDS);

            assertTrue(failure(factory) instanceof SQLTransientConnectionException);
            assertEquals(attempts.get(), 2, "The failure that was in flight must still open the breaker");
        } finally {
            finishFirst.countDown();
            worker.shutdownNow();
        }
    }

    @DataProvider
    public Object[][] jitterDelays() {
        return new Object[][] { { 1000L }, { 2000L }, { 4000L }, { 5000L } };
    }

    @Test(dataProvider = "jitterDelays")
    public void productionJitterIsBetweenZeroAndATenthOfTheDelay(long delay) {
        long smallest = Long.MAX_VALUE;
        long largest = Long.MIN_VALUE;

        for (int draw = 0; draw < 2000; draw++) {
            long jitter = CircuitBreakerConnectionFactory.productionJitter(delay);
            smallest = Math.min(smallest, jitter);
            largest = Math.max(largest, jitter);
        }

        assertTrue(smallest >= 0, "Smallest jitter: " + smallest);
        assertTrue(largest <= delay / 10, "Largest jitter: " + largest);
        assertTrue(largest > 0, "The jitter must not be constant zero");
    }

    @Test
    public void productionJitterCanReachATenthOfTheDelay() {
        boolean reached = false;

        for (int draw = 0; draw < 5000 && !reached; draw++) {
            reached = CircuitBreakerConnectionFactory.productionJitter(1000) == 100;
        }

        assertTrue(reached, "The bound of a tenth of the delay is inclusive");
    }

    @Test
    public void breakerIsOpenBeforeTheRejectedConnectionIsClosed() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger attemptsWhileClosing = new AtomicInteger(-1);
        AtomicBoolean closing = new AtomicBoolean();
        RecordingConnection database = new RecordingConnection();
        database.valid = false;
        CircuitBreakerConnectionFactory factory = validatingFactory(attempts, database, null);
        database.onClose = () -> {
            if (closing.compareAndSet(false, true)) {
                failure(factory);
                attemptsWhileClosing.set(attempts.get());
            }
        };

        failure(factory);

        assertEquals(attemptsWhileClosing.get(), 1,
                "A request arriving while the rejected connection is closed must already be paused");
    }

    private static CircuitBreakerConnectionFactory failingFactory(AtomicLong clock, AtomicInteger attempts,
            LongUnaryOperator jitter, Logger log) {
        return new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
        }, false, null, 0, clock::get, jitter, log);
    }

    /**
     * Runs one failing attempt per pause and checks that the next attempt is rejected one
     * nanosecond before the pause ends and reaches the database when it ends.
     */
    private static void assertPauses(CircuitBreakerConnectionFactory factory, AtomicLong clock,
            AtomicInteger attempts, long... pausesMillis) {
        for (long pause : pausesMillis) {
            failure(factory);
            int attemptsAfterFailure = attempts.get();
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(pause) - 1);
            failure(factory);
            assertEquals(attempts.get(), attemptsAfterFailure, "Attempt allowed before the pause of " + pause + " ms ended");
            clock.incrementAndGet();
        }
        int attemptsBeforeLastProbe = attempts.get();
        failure(factory);
        assertEquals(attempts.get(), attemptsBeforeLastProbe + 1, "No attempt after the last pause ended");
    }

    private static CircuitBreakerConnectionFactory validatingFactory(AtomicInteger attempts,
            RecordingConnection database, String query) {
        return new CircuitBreakerConnectionFactory(() -> {
            attempts.incrementAndGet();
            return database.connection;
        }, true, query, VALIDATION_TIMEOUT_SECONDS, new AtomicLong()::get, delay -> 0, TEST_LOG);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable failure) throws T {
        throw (T) failure;
    }

    private static ConnectionFactory failing(SQLException failure) {
        return () -> {
            throw failure;
        };
    }

    private static ConnectionFactory failing(RuntimeException failure) {
        return () -> {
            throw failure;
        };
    }

    private static SQLException borrowFailure(PoolingDataSource<PoolableConnection> dataSource) {
        return expectThrows(SQLException.class, () -> {
            try (Connection unexpected = dataSource.getConnection()) {
                fail("Expected connection creation to fail, but received " + unexpected);
            }
        });
    }

    private static SQLException failure(ConnectionFactory factory) {
        return expectThrows(SQLException.class, () -> factory.createConnection());
    }

    private static void await(CountDownLatch latch) throws SQLException {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                throw new SQLException("test latch timed out");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new SQLException(ex);
        }
    }

    private static Connection connection() {
        return connection(() -> true, new AtomicBoolean(), new AtomicInteger());
    }

    private static Connection connection(Validation validation, AtomicBoolean closed, AtomicInteger validations) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "close": closed.set(true); return null;
                    case "isClosed": return closed.get();
                    case "isValid": validations.incrementAndGet(); return validation.isValid() && !closed.get();
                    case "getAutoCommit": return true;
                    case "getTransactionIsolation": return Connection.TRANSACTION_READ_COMMITTED;
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == args[0];
                    case "toString": return "TestConnection";
                    default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                    }
                });
    }

    /**
     * Attempt 1 opens the breaker. Probe 1 (attempt 2) hangs, probe 2 (attempt 3) starts after the 30 s probe
     * timeout and also hangs. Each probe ends when released, with its own outcome; later attempts follow
     * {@link #available}.
     */
    private static final class ReplacedProbes implements AutoCloseable {
        final AtomicLong clock = new AtomicLong();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicBoolean available = new AtomicBoolean(true);
        final RecordingLog log = new RecordingLog();
        final CountDownLatch[] started = {new CountDownLatch(1), new CountDownLatch(1)};
        final CountDownLatch[] released = {new CountDownLatch(1), new CountDownLatch(1)};
        final Future<?>[] probes = new Future<?>[2];
        final boolean[] succeeds;
        final ExecutorService workers = Executors.newFixedThreadPool(2);
        final CircuitBreakerConnectionFactory factory;

        ReplacedProbes(boolean firstProbeSucceeds, boolean secondProbeSucceeds) {
            succeeds = new boolean[] {firstProbeSucceeds, secondProbeSucceeds};
            factory = new CircuitBreakerConnectionFactory(() -> {
                int attempt = attempts.incrementAndGet();
                if (attempt == 1) {
                    throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
                }
                if (attempt <= 3) {
                    started[attempt - 2].countDown();
                    await(released[attempt - 2]);
                    if (!succeeds[attempt - 2]) {
                        throw new SQLException("probe failed", CONNECTION_EXCEPTION_SQL_STATE);
                    }
                } else if (!available.get()) {
                    throw new SQLException("offline", CONNECTION_EXCEPTION_SQL_STATE);
                }
                return connection();
            }, false, null, 0, clock::get, delay -> 0, log.logger);
        }

        void startBothProbes() throws InterruptedException {
            failure(factory);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
            probes[0] = workers.submit(() -> openAndClose(factory));
            assertTrue(started[0].await(3, TimeUnit.SECONDS));
            clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
            probes[1] = workers.submit(() -> openAndClose(factory));
            assertTrue(started[1].await(3, TimeUnit.SECONDS));
        }

        /** Lets one probe end and checks that its caller got the configured outcome. */
        void finish(int probe) throws Exception {
            released[probe].countDown();
            if (succeeds[probe]) {
                probes[probe].get(3, TimeUnit.SECONDS);
            } else {
                ExecutionException failure = expectThrows(ExecutionException.class,
                        () -> probes[probe].get(3, TimeUnit.SECONDS));
                assertTrue(failure.getCause() instanceof SQLTransientConnectionException, "Cause: " + failure.getCause());
            }
        }

        @Override
        public void close() {
            released[0].countDown();
            released[1].countDown();
            workers.shutdownNow();
        }

        private static Void openAndClose(ConnectionFactory factory) throws SQLException {
            factory.createConnection().close();
            return null;
        }
    }

    /** A connection that records how the breaker validates it. */
    private static final class RecordingConnection {
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger statementsClosed = new AtomicInteger();
        final AtomicInteger resultsClosed = new AtomicInteger();
        final List<Integer> isValidTimeouts = new CopyOnWriteArrayList<>();
        final List<String> preparedSql = new CopyOnWriteArrayList<>();
        final List<Integer> queryTimeouts = new CopyOnWriteArrayList<>();
        volatile boolean valid = true;
        volatile boolean hasRow = true;
        volatile Throwable isValidFailure;
        volatile Throwable queryFailure;
        volatile Throwable closeFailure;
        volatile Runnable onClose;
        final Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "close":
                        closed.set(true);
                        if (onClose != null) {
                            onClose.run();
                        }
                        if (closeFailure != null) {
                            throw closeFailure;
                        }
                        return null;
                    case "isClosed": return closed.get();
                    case "isValid":
                        isValidTimeouts.add((Integer) args[0]);
                        if (isValidFailure != null) {
                            throw isValidFailure;
                        }
                        return valid;
                    case "prepareStatement":
                        preparedSql.add((String) args[0]);
                        return statement();
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == args[0];
                    case "toString": return "RecordingConnection";
                    default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                    }
                });

        void failWith(String query, Throwable failure) {
            if (query == null) {
                isValidFailure = failure;
            } else {
                queryFailure = failure;
            }
        }

        private PreparedStatement statement() {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "setQueryTimeout": queryTimeouts.add((Integer) args[0]); return null;
                        case "executeQuery":
                            if (queryFailure != null) {
                                throw queryFailure;
                            }
                            return result();
                        case "close": statementsClosed.incrementAndGet(); return null;
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                        }
                    });
        }

        private ResultSet result() {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "next": return hasRow;
                        case "close": resultsClosed.incrementAndGet(); return null;
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                        }
                    });
        }
    }

    /** A logger that records the level, the format and the flattened arguments of every call. */
    static final class RecordingLog {
        final List<LogEvent> events = new CopyOnWriteArrayList<>();
        final Logger logger = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(),
                new Class<?>[] {Logger.class}, (proxy, method, args) -> {
                    if (args != null && args.length > 0 && args[0] instanceof String) {
                        List<Object> arguments = new ArrayList<>();
                        for (int index = 1; index < args.length; index++) {
                            if (args[index] instanceof Object[]) {
                                arguments.addAll(Arrays.asList((Object[]) args[index]));
                            } else {
                                arguments.add(args[index]);
                            }
                        }
                        events.add(new LogEvent(method.getName(), (String) args[0], arguments));
                    }
                    return JdbcProxyDefaults.defaultValue(method.getReturnType());
                });

        List<LogEvent> events(String level) {
            List<LogEvent> matching = new ArrayList<>();
            for (LogEvent event : events) {
                if (event.level.equals(level)) {
                    matching.add(event);
                }
            }
            return matching;
        }
    }

    static final class LogEvent {
        final String level;
        final String format;
        final List<Object> arguments;

        LogEvent(String level, String format, List<Object> arguments) {
            this.level = level;
            this.format = format;
            this.arguments = arguments;
        }

        @Override
        public String toString() {
            return level + " " + format + " " + arguments;
        }
    }

    @FunctionalInterface
    interface Validation {
        boolean isValid() throws SQLException;
    }
}
