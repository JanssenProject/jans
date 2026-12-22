/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import io.jans.orm.exception.operation.ConnectionException;

/**
 * Checks that the SQL pool and the message pool really create their physical connections through the
 * circuit breaker, and that the SQL pool validates new connections only when the pool validates on
 * borrow or on create. The database is a fake JDBC driver that answers only to its own URL scheme, so no
 * database is needed and no other test is affected.
 */
public class ConnectionProviderBreakerWiringTest {

    private static final int REFUSED_ATTEMPTS = 20;
    // 1000 ms first pause minus at most 10% jitter
    private static final long MIN_PAUSE_MILLIS = 900;
    private static final int VALIDATION_TIMEOUT_SECONDS = 5;

    private FakeDriver driver;
    private SqlConnectionProvider sqlProvider;
    private SqConnectionProviderPool messagePool;
    /** Holds the idle connection left by start-up, so the next borrow must create one. */
    private Connection heldConnection;

    @BeforeMethod
    public void setUp() throws SQLException {
        driver = new FakeDriver();
        DriverManager.registerDriver(driver);
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws SQLException {
        try {
            if (heldConnection != null) {
                heldConnection.close();
            }
        } finally {
            heldConnection = null;
            try {
                if (sqlProvider != null) {
                    sqlProvider.destroy();
                }
            } finally {
                sqlProvider = null;
                try {
                    if (messagePool != null) {
                        messagePool.destroy();
                    }
                } finally {
                    messagePool = null;
                    if (driver != null) {
                        DriverManager.deregisterDriver(driver);
                        driver = null;
                    }
                }
            }
        }
    }

    @Test(timeOut = 30000)
    public void sqlConnectionProviderPausesNewConnectionsAfterARefusedLogin() throws Exception {
        createSqlProvider();
        heldConnection = sqlProvider.getConnection();
        int connectsBefore = driver.connects.get();
        driver.refuseLogin = true;

        long elapsedNanos = refuseBorrows(sqlProvider::getConnection);

        assertOnlyProbesReachedTheDatabase(driver.connects.get() - connectsBefore, elapsedNanos);
    }

    @Test(timeOut = 30000)
    public void sqlConnectionProviderReportsRefusedLoginWithAnySqlStateAsConnectionFailure() throws Exception {
        createSqlProvider();
        heldConnection = sqlProvider.getConnection();
        driver.refuseLogin = true;
        driver.refusalSqlState = "3D000";

        ConnectionException failure = expectThrows(ConnectionException.class, sqlProvider::getConnection);

        SQLTransientConnectionException connectionFailure = null;
        for (Throwable cause = failure; cause != null && connectionFailure == null; cause = cause.getCause()) {
            if (cause instanceof SQLTransientConnectionException) {
                connectionFailure = (SQLTransientConnectionException) cause;
            }
        }
        assertNotNull(connectionFailure, "No connection failure in the chain of " + failure);
        assertEquals(connectionFailure.getSQLState(), "08001");
        assertSame(connectionFailure.getCause(), driver.lastRefusal, "The driver exception must stay the cause");
        assertEquals(((SQLException) connectionFailure.getCause()).getSQLState(), "3D000");
    }

    @Test(timeOut = 30000)
    public void sqlConnectionProviderCountsFailedValidationOfNewConnectionAsFailedAttempt() throws Exception {
        createSqlProvider();
        heldConnection = sqlProvider.getConnection();
        int connectsBefore = driver.connects.get();
        int queriesBefore = driver.validationQueries.size();
        int isValidBefore = driver.isValidTimeouts.size();
        int timeoutsBefore = driver.queryTimeouts.size();
        driver.failValidation = true;

        long elapsedNanos = refuseBorrows(sqlProvider::getConnection);

        int connects = driver.connects.get() - connectsBefore;
        assertOnlyProbesReachedTheDatabase(connects, elapsedNanos);
        assertEveryEntry(driver.validationQueries.subList(queriesBefore, driver.validationQueries.size()), connects,
                "SELECT 1", "The breaker must run the validation query of the pool once per new connection");
        assertEveryEntry(driver.queryTimeouts.subList(timeoutsBefore, driver.queryTimeouts.size()), connects,
                VALIDATION_TIMEOUT_SECONDS, "The breaker must use the validation timeout of the pool");
        assertEquals(driver.isValidTimeouts.size() - isValidBefore, 0, "isValid must not be used with a query");
    }

    @Test(timeOut = 30000)
    public void sqlConnectionProviderUsesIsValidWhenPoolValidationIsDisabledButTestOnBorrowIsOn() throws Exception {
        createSqlProvider("connection.pool.validation-enabled", "false", "connection.pool.test-on-borrow", "true");
        heldConnection = sqlProvider.getConnection();
        int connectsBefore = driver.connects.get();
        int queriesBefore = driver.validationQueries.size();
        int isValidBefore = driver.isValidTimeouts.size();
        driver.failValidation = true;

        long elapsedNanos = refuseBorrows(sqlProvider::getConnection);

        int connects = driver.connects.get() - connectsBefore;
        assertOnlyProbesReachedTheDatabase(connects, elapsedNanos);
        assertEquals(driver.validationQueries.size() - queriesBefore, 0, "Without a pool query isValid is used");
        assertEveryEntry(driver.isValidTimeouts.subList(isValidBefore, driver.isValidTimeouts.size()), connects,
                VALIDATION_TIMEOUT_SECONDS, "isValid must run once per new connection with the validation timeout");
    }

    @Test(timeOut = 30000)
    public void sqlConnectionProviderValidatesNewConnectionsWhenOnlyTestOnCreateIsOn() throws Exception {
        createSqlProvider("connection.pool.test-on-borrow", "false", "connection.pool.test-on-create", "true");
        heldConnection = sqlProvider.getConnection();
        int connectsBefore = driver.connects.get();
        int queriesBefore = driver.validationQueries.size();
        driver.failValidation = true;

        long elapsedNanos = refuseBorrows(sqlProvider::getConnection);

        int connects = driver.connects.get() - connectsBefore;
        assertOnlyProbesReachedTheDatabase(connects, elapsedNanos);
        assertEveryEntry(driver.validationQueries.subList(queriesBefore, driver.validationQueries.size()), connects,
                "SELECT 1", "The breaker must validate each new connection");
    }

    @Test(timeOut = 30000)
    public void sqlConnectionProviderDoesNotValidateNewConnectionsWhenTestOnBorrowIsOff() throws Exception {
        createSqlProvider("connection.pool.test-on-borrow", "false");
        heldConnection = sqlProvider.getConnection();
        int connectsBefore = driver.connects.get();
        int queriesBefore = driver.validationQueries.size();
        int isValidBefore = driver.isValidTimeouts.size();
        driver.failValidation = true;

        try (Connection created = sqlProvider.getConnection()) {
            assertFalse(created.isClosed());
        }

        assertEquals(driver.connects.get() - connectsBefore, 1);
        assertEquals(driver.validationQueries.size() - queriesBefore, 0, "No validation without test-on-borrow");
        assertEquals(driver.isValidTimeouts.size() - isValidBefore, 0, "No validation without test-on-borrow");
    }

    @DataProvider
    public Object[][] circuitBreakerSwitchValues() {
        return new Object[][] {
            { null, true }, { "", true }, { "  ", true }, { "true", true }, { "TRUE", true }, { " TRUE ", true },
            { "ture", true }, { "yes", true }, { "false", false }, { "FALSE", false }, { "FALSE ", false }
        };
    }

    @Test(timeOut = 30000, dataProvider = "circuitBreakerSwitchValues")
    public void sqlConnectionProviderReportsRefusedLoginAsBreakerFailureOnlyWhenBreakerIsEnabled(String switchValue,
            boolean breakerEnabled) throws Exception {
        createSqlProvider(switchProperty(switchValue));
        heldConnection = sqlProvider.getConnection();
        driver.refuseLogin = true;
        driver.refusalSqlState = "3D000";

        ConnectionException failure = expectThrows(ConnectionException.class, sqlProvider::getConnection);

        boolean driverFailureReachedCaller = false;
        boolean breakerFailureReachedCaller = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            driverFailureReachedCaller |= cause == driver.lastRefusal;
            breakerFailureReachedCaller |= cause instanceof SQLTransientConnectionException;
        }
        assertTrue(driverFailureReachedCaller, "The driver exception must be in the chain of " + failure);
        assertEquals(breakerFailureReachedCaller, breakerEnabled, "Chain: " + failure);
    }

    @Test(timeOut = 30000, dataProvider = "circuitBreakerSwitchValues")
    public void sqlConnectionProviderPausesAfterARefusedLoginOnlyWhenBreakerIsEnabled(String switchValue,
            boolean breakerEnabled) throws Exception {
        createSqlProvider(switchProperty(switchValue));
        heldConnection = sqlProvider.getConnection();
        int connectsBefore = driver.connects.get();
        driver.refuseLogin = true;

        long elapsedNanos = refuseBorrows(sqlProvider::getConnection);

        int connects = driver.connects.get() - connectsBefore;
        if (breakerEnabled) {
            assertOnlyProbesReachedTheDatabase(connects, elapsedNanos);
        } else {
            assertEquals(connects, REFUSED_ATTEMPTS, "Without the breaker every borrow must reach the driver");
        }
    }

    @Test(timeOut = 30000, dataProvider = "circuitBreakerSwitchValues")
    public void sqlConnectionProviderValidatesNewConnectionOnceMoreOnlyWhenBreakerIsEnabled(String switchValue,
            boolean breakerEnabled) throws Exception {
        createSqlProvider(switchProperty(switchValue));
        heldConnection = sqlProvider.getConnection();
        int queriesBefore = driver.validationQueries.size();

        try (Connection created = sqlProvider.getConnection()) {
            assertFalse(created.isClosed());
        }

        int expectedQueries = breakerEnabled ? 2 : 1;
        assertEquals(driver.validationQueries.size() - queriesBefore, expectedQueries,
                "The pool validates a new connection once; the breaker adds one validation");
    }

    @Test(timeOut = 30000)
    public void messagePoolPausesNewConnectionsAfterARefusedLogin() throws Exception {
        createMessagePool();
        heldConnection = messagePool.getConnection();
        int connectsBefore = driver.connects.get();
        driver.refuseLogin = true;

        long elapsedNanos = refuseBorrows(messagePool::getConnection);

        assertOnlyProbesReachedTheDatabase(driver.connects.get() - connectsBefore, elapsedNanos);
    }

    @Test(timeOut = 30000)
    public void messagePoolDoesNotValidateNewConnections() throws Exception {
        createMessagePool();
        heldConnection = messagePool.getConnection();
        int connectsBefore = driver.connects.get();
        int queriesBefore = driver.validationQueries.size();
        int isValidBefore = driver.isValidTimeouts.size();
        driver.failValidation = true;

        try (Connection created = messagePool.getConnection()) {
            assertFalse(created.isClosed());
        }

        assertEquals(driver.connects.get() - connectsBefore, 1);
        assertEquals(driver.validationQueries.size() - queriesBefore, 0);
        assertEquals(driver.isValidTimeouts.size() - isValidBefore, 0);
    }

    /** Borrows {@link #REFUSED_ATTEMPTS} times, expects each borrow to fail and returns the time it took. */
    private static long refuseBorrows(ConnectionSource source) {
        long start = System.nanoTime();
        for (int attempt = 0; attempt < REFUSED_ATTEMPTS; attempt++) {
            expectThrows(ConnectionException.class, source::getConnection);
        }
        return System.nanoTime() - start;
    }

    /**
     * The first failed attempt reaches the database and so does one probe after each pause. Every pause is at
     * least MIN_PAUSE_MILLIS (the first pause, 1000 ms, minus its 10% jitter; later pauses are longer), so at most
     * one probe per MIN_PAUSE_MILLIS can reach the database, however slow the machine is, and never one per borrow.
     */
    private static void assertOnlyProbesReachedTheDatabase(int connects, long elapsedNanos) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        long allowed = 1 + elapsedMillis / MIN_PAUSE_MILLIS;
        assertTrue(connects >= 1 && connects <= allowed, "Connections opened: " + connects + ", allowed 1 to "
                + allowed + " after " + elapsedMillis + " ms");
    }

    private static void assertEveryEntry(List<?> entries, int expectedSize, Object expected, String message) {
        assertEquals(entries.size(), expectedSize, message + ", entries: " + entries);
        for (Object entry : entries) {
            assertEquals(entry, expected, message);
        }
    }

    private static String[] switchProperty(String switchValue) {
        return switchValue == null ? new String[0]
                : new String[] {"connection.pool.circuit-breaker-enabled", switchValue};
    }

    private void createSqlProvider(String... extraProperties) {
        sqlProvider = new SqlConnectionProvider(properties(extraProperties));
        sqlProvider.create();
        assertTrue(sqlProvider.isCreated(), "The provider could not connect to the fake driver");
    }

    private void createMessagePool() {
        // The pool reads the eviction time whenever the maximum wait time is set, so both are set
        messagePool = new SqConnectionProviderPool(properties("connection.pool.min-evictable-idle-time-millis", "60000"));
        messagePool.create();
        assertTrue(messagePool.isCreated(), "The pool could not connect to the fake driver");
    }

    private Properties properties(String... extraProperties) {
        Properties properties = new Properties();
        properties.setProperty("connection.uri", driver.url);
        properties.setProperty("auth.userName", "fake-user");
        properties.setProperty("auth.userPassword", "fake-password");
        properties.setProperty("db.schema.name", "public");
        properties.setProperty("connection.pool.max-total", "4");
        properties.setProperty("connection.pool.min-idle", "0");
        properties.setProperty("connection.pool.max-wait-time-millis", "1000");
        properties.setProperty("connection.pool.create-max-wait-time-millis", "1000");
        for (int index = 0; index < extraProperties.length; index += 2) {
            properties.setProperty(extraProperties[index], extraProperties[index + 1]);
        }
        return properties;
    }

    /** Borrows a connection from a pool; both pools have a method of this shape. */
    @FunctionalInterface
    private interface ConnectionSource {
        Connection getConnection() throws SQLException;
    }

    /** A JDBC driver that answers only to its own random URL and records what the pools do. */
    private static final class FakeDriver implements Driver {
        final String url = "jdbc:jans-fake:" + UUID.randomUUID();
        final AtomicInteger connects = new AtomicInteger();
        final List<String> validationQueries = new CopyOnWriteArrayList<>();
        final List<Integer> queryTimeouts = new CopyOnWriteArrayList<>();
        final List<Integer> isValidTimeouts = new CopyOnWriteArrayList<>();
        volatile boolean refuseLogin;
        volatile String refusalSqlState = "08001";
        volatile SQLException lastRefusal;
        volatile boolean failValidation;

        @Override
        public Connection connect(String requestedUrl, Properties info) throws SQLException {
            if (!acceptsURL(requestedUrl)) {
                return null;
            }
            connects.incrementAndGet();
            if (refuseLogin) {
                lastRefusal = new SQLException("refused", refusalSqlState);
                throw lastRefusal;
            }
            return connection();
        }

        @Override
        public boolean acceptsURL(String requestedUrl) {
            return url.equals(requestedUrl);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String requestedUrl, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger(FakeDriver.class.getName());
        }

        private Connection connection() {
            AtomicBoolean closed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "close": closed.set(true); return null;
                        case "isClosed": return closed.get();
                        case "isValid": isValidTimeouts.add((Integer) args[0]); return !failValidation;
                        case "prepareStatement": validationQueries.add((String) args[0]); return statement();
                        case "getMetaData": return metaData();
                        case "getAutoCommit": return true;
                        case "getTransactionIsolation": return Connection.TRANSACTION_READ_COMMITTED;
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        case "toString": return "FakeConnection";
                        default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                        }
                    });
        }

        private PreparedStatement statement() {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "setQueryTimeout": queryTimeouts.add((Integer) args[0]); return null;
                        case "executeQuery":
                            if (failValidation) {
                                throw new SQLException("terminated", "08006");
                            }
                            return resultSet(true);
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                        }
                    });
        }

        private static DatabaseMetaData metaData() {
            return (DatabaseMetaData) Proxy.newProxyInstance(DatabaseMetaData.class.getClassLoader(),
                    new Class<?>[] {DatabaseMetaData.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "getDatabaseProductName": return "PostgreSQL";
                        case "getDatabaseProductVersion": return "16.0";
                        case "getDatabaseMajorVersion": return 16;
                        case "getTables": return resultSet(false);
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                        }
                    });
        }

        private static ResultSet resultSet(boolean hasRow) {
            AtomicBoolean pending = new AtomicBoolean(hasRow);
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "next": return pending.getAndSet(false);
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        default: return JdbcProxyDefaults.defaultValue(method.getReturnType());
                        }
                    });
        }
    }
}
