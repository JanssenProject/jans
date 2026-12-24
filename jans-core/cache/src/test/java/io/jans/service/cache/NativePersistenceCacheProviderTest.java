/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.service.cache;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.ConnectionException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.exception.operation.EntryNotFoundException;

public class NativePersistenceCacheProviderTest {

    private static final String KEY = "cache-key";
    private static final String BASE_DN = "o=jans";
    private static final String READ_FAILURE_WARNING = "Failed to read cache entry, database unavailable, cause: {}";

    private final Map<String, LinkedList<Object>> outcomes = new HashMap<>();
    private final List<String> calls = new ArrayList<>();
    private final List<LogEvent> logEvents = new ArrayList<>();
    private String persistenceType;
    private NativePersistenceCacheEntity foundEntity;
    private PersistenceEntryManager entryManager;
    private NativePersistenceCacheProvider provider;

    @BeforeMethod
    public void setUp() throws Exception {
        outcomes.clear();
        calls.clear();
        logEvents.clear();
        foundEntity = null;

        entryManager = (PersistenceEntryManager) Proxy.newProxyInstance(
                PersistenceEntryManager.class.getClassLoader(), new Class<?>[] { PersistenceEntryManager.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "getPersistenceType": return persistenceType;
                    case "hasBranchesSupport": return false;
                    case "hasExpirationSupport": return false;
                    case "encodeTime": return "20260101000000.000Z";
                    case "find": return answer("find", foundEntity);
                    case "merge": return answer("merge", null);
                    case "persist": return answer("persist", null);
                    case "remove": return args.length == 4 ? answer("removeBatch", 0) : answer("remove", 1);
                    case "toString": return "FakePersistenceEntryManager";
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == args[0];
                    default: throw new UnsupportedOperationException(method.getName());
                    }
                });

        createProvider("sql", false, false);
    }

    @DataProvider
    public Object[][] connectionFailures() {
        return new Object[][] {
            { new ConnectionException("database unavailable") },
            { new EntryPersistenceException("failed",
                    new RuntimeException(new SQLException("connection refused", "08001"))) },
            { new EntryPersistenceException("failed", new SQLException("connection reset", "08S01")) },
            { new EntryPersistenceException("failed", new SQLTransientConnectionException("transient")) },
            { new EntryPersistenceException("failed",
                    new SQLException("no connection from pool", new NoSuchElementException("pool exhausted"))) },
            { persistenceFailure(new SQLRecoverableException("link failure")) },
            { persistenceFailure(new SQLNonTransientConnectionException("connection closed")) },
            { persistenceFailure(new SQLException("too many connections", "08004")) },
            { persistenceFailure(new SQLException("administrator command", "57P01")) },
            { persistenceFailure(new SQLException("crash of another server process", "57P02")) },
            { persistenceFailure(new SQLException("the database system is starting up", "57P03")) },
            { persistenceFailure(new SQLException("too many clients", "53300")) },
            { persistenceFailure(new SQLException("out of memory", "53200")) },
            { persistenceFailure(new SQLException("password authentication failed", "28P01")) },
            { persistenceFailure(new SQLException("access denied", "28000")) },
            { persistenceFailure(new SQLTransientConnectionException("Database connection creation failed", "08001",
                    new SQLException("database does not exist", "3D000"))) }
        };
    }

    @DataProvider
    public Object[][] otherFailures() {
        return new Object[][] {
            { new EntryPersistenceException("Failed to find entry: 'uuid=x'") },
            { new IllegalStateException("unexpected") },
            { persistenceFailure(new SQLException("could not serialize access", "40001")) },
            { persistenceFailure(new SQLException("deadlock detected", "40P01")) },
            { persistenceFailure(new SQLException("relation does not exist", "42P01")) },
            { persistenceFailure(new SQLException("duplicate key", "23505")) },
            { persistenceFailure(new SQLException("canceling statement due to statement timeout", "57014")) },
            { persistenceFailure(new SQLException("read-only transaction", "25006")) },
            { persistenceFailure(new SQLException("table does not exist", "42S02")) },
            { persistenceFailure(new SQLException("integrity constraint violation", "23000")) },
            { persistenceFailure(new SQLException("transaction rolled back", "70100")) },
            { persistenceFailure(new SQLException("general error", "HY000")) },
            { persistenceFailure(new SQLException("no state and no cause")) },
            { persistenceFailure(new SQLException("no state", new IllegalStateException("unexpected"))) },
            { persistenceFailure(new SQLException("x", "42P01", new NoSuchElementException())) }
        };
    }

    @DataProvider
    public Object[][] nonSqlTypes() {
        return new Object[][] { { "ldap" }, { "couchbase" } };
    }

    @Test
    public void getReturnsNullWhenEntryIsMissing() {
        queue("find", new EntryPersistenceException("Failed to find entry: 'uuid=x'"));

        Object value = provider.get(KEY);

        assertNull(value);
    }

    @Test(dataProvider = "connectionFailures")
    public void getPropagatesConnectionFailure(Throwable failure) {
        queue("find", failure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.get(KEY));

        assertReportsFailure(thrown, failure);
        assertEquals(events("warn").size(), 1, "One line per failed lookup");
    }

    @Test(dataProvider = "otherFailures")
    public void getReturnsNullWhenFailureIsNotAConnectionFailure(Throwable failure) {
        queue("find", failure);

        Object value = provider.get(KEY);

        assertNull(value);
        assertEquals(calls, List.of("find"), "An unexpected failure must not cause another call");
        assertTrue(logEvents.isEmpty(), "A miss is not logged");
    }

    @Test
    public void getReturnsNullAndAttemptsCleanupOfExpiredEntry() {
        createProvider("sql", false, true);
        foundEntity = expiredEntity();

        Object value = provider.get(KEY);

        assertNull(value);
        // get passes the already hashed key to remove, which hashes it again, so against real storage
        // the expired entry is not the one looked up. The fake answers find for any DN, so this test
        // pins only the call sequence.
        assertEquals(calls, List.of("find", "find", "remove"));
    }

    @Test
    public void getReturnsNullWithoutRemovingExpiredEntryWhenDeleteOnGetIsOff() {
        foundEntity = expiredEntity();

        Object value = provider.get(KEY);

        assertNull(value);
        assertEquals(calls, List.of("find"));
    }

    @Test
    public void getReturnsNullWhenRemovingExpiredEntryFails() {
        createProvider("sql", false, true);
        queue("find", expiredEntity(), new ConnectionException("database unavailable"));

        Object value = provider.get(KEY);

        assertNull(value, "The expired entry is a miss, whatever happens to its removal");
        assertEquals(calls, List.of("find", "find"));
        assertEquals(events("warn").size(), 1);
    }

    @Test
    public void getLogsOneWarningWithRootCauseClassOnly() {
        EntryPersistenceException failure = persistenceFailure(new SQLException("password=hunter2", "08001"));
        queue("find", failure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.get(KEY));

        assertReportsFailure(thrown, failure);
        assertOnlyWarningNamesRootCauseClass(READ_FAILURE_WARNING);
    }

    @Test
    public void hasKeyReturnsFalseWhenEntryIsMissing() {
        queue("find", new EntryPersistenceException("Failed to find entry: 'uuid=x'"));

        boolean found = provider.hasKey(KEY);

        assertFalse(found);
    }

    @Test(dataProvider = "connectionFailures")
    public void hasKeyPropagatesConnectionFailure(Throwable failure) {
        queue("find", failure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.hasKey(KEY));

        assertReportsFailure(thrown, failure);
        assertEquals(events("warn").size(), 1, "One line per failed lookup");
    }

    @Test(dataProvider = "otherFailures")
    public void hasKeyReturnsFalseWhenFailureIsNotAConnectionFailure(Throwable failure) {
        queue("find", failure);

        boolean found = provider.hasKey(KEY);

        assertFalse(found);
        assertEquals(calls, List.of("find"), "An unexpected failure must not cause another call");
        assertTrue(logEvents.isEmpty(), "A miss is not logged");
    }

    @Test
    public void hasKeyLogsOneWarningWithRootCauseClassOnly() {
        EntryPersistenceException failure = persistenceFailure(new SQLException("password=hunter2", "08001"));
        queue("find", failure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.hasKey(KEY));

        assertReportsFailure(thrown, failure);
        assertOnlyWarningNamesRootCauseClass(READ_FAILURE_WARNING);
    }

    @Test
    public void putInsertsWhenUpdateFindsNoEntry() {
        queue("merge", new EntryPersistenceException("failed", new EntryNotFoundException("Failed to update entry")));

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("merge", "persist"));
    }

    @Test(dataProvider = "connectionFailures")
    public void putPropagatesConnectionFailureWithoutRetryingInsert(Throwable failure) {
        queue("merge", failure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.put(60, KEY, "value"));

        assertReportsFailure(thrown, failure);
        assertEquals(calls, List.of("merge"), "A failed update must not be retried as an insert");
        assertTrue(logEvents.isEmpty(), "put raises without logging");
    }

    @Test
    public void putPropagatesConnectionFailureOfTheInsert() {
        queue("merge", new EntryPersistenceException("failed", new EntryNotFoundException("Failed to update entry")));
        ConnectionException insertFailure = new ConnectionException("database unavailable");
        queue("persist", insertFailure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.put(60, KEY, "value"));

        assertSame(thrown, insertFailure);
        assertEquals(calls, List.of("merge", "persist"));
    }

    @Test
    public void putDoesNotInsertWhenUpdateFailsForAnotherReason() {
        queue("merge", new EntryPersistenceException("failed", new IllegalStateException("unexpected")));

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("merge"), "Only a missing entry may be inserted");
        assertFalse(events("error").isEmpty(), "The failure must be logged");
    }

    @Test(dataProvider = "otherFailures")
    public void putDoesNotInsertWhenUpdateFailsForAnotherFailureType(Throwable failure) {
        queue("merge", failure);

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("merge"));
    }

    @Test
    public void putLogsWhenUpdateFailsWithAnotherRuntimeException() {
        queue("merge", new IllegalStateException("unexpected"));

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("merge"));
        assertFalse(events("error").isEmpty(), "The failure must be logged");
    }

    @Test
    public void putLogsWhenInsertFallbackFailsForAnotherReason() {
        queue("merge", new EntryPersistenceException("failed", new EntryNotFoundException("Failed to update entry")));
        queue("persist", new IllegalStateException("unexpected"));

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("merge", "persist"));
        assertFalse(events("error").isEmpty(), "The failure must be logged");
    }

    @Test
    public void putReplacesEntryWhenInsertFindsDuplicate() {
        createProvider("sql", true, false);
        queue("persist", duplicateEntry());
        queue("find", null, existingEntity());

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("find", "persist", "find", "remove", "persist"));
        assertTrue(events("error").isEmpty(), "A replaced duplicate is not an error");
    }

    @Test(dataProvider = "connectionFailures")
    public void putPropagatesConnectionFailureDuringDuplicateRetry(Throwable failure) {
        createProvider("sql", true, false);
        queue("persist", duplicateEntry());
        queue("find", null, failure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.put(60, KEY, "value"));

        assertReportsFailure(thrown, failure);
        assertEquals(calls, List.of("find", "persist", "find"), "A lost removal must not be followed by an insert");
    }

    @Test(dataProvider = "connectionFailures")
    public void putPropagatesConnectionFailureOfTheInsertDuringDuplicateRetry(Throwable failure) {
        createProvider("sql", true, false);
        queue("persist", duplicateEntry(), failure);
        queue("find", null, existingEntity());

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.put(60, KEY, "value"));

        assertReportsFailure(thrown, failure);
        assertEquals(calls, List.of("find", "persist", "find", "remove", "persist"));
    }

    @Test
    public void putLogsWhenDuplicateRetryFailsForAnotherReason() {
        createProvider("sql", true, false);
        queue("persist", duplicateEntry(), new IllegalStateException("unexpected"));
        queue("find", null, existingEntity());

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("find", "persist", "find", "remove", "persist"));
        assertFalse(events("error").isEmpty(), "The failure must be logged");
    }

    @Test(dataProvider = "connectionFailures")
    public void putWithoutUpdateFirstPropagatesConnectionFailureOfTheRemoval(Throwable failure) {
        createProvider("sql", true, false);
        queue("find", failure);

        Throwable thrown = expectThrows(ConnectionException.class, () -> provider.put(60, KEY, "value"));

        assertReportsFailure(thrown, failure);
        assertEquals(calls, List.of("find"), "A lost removal must not be followed by an insert");
    }

    @Test(dataProvider = "otherFailures")
    public void putWithoutUpdateFirstInsertsWhenLookupFailsForAnotherReason(Throwable failure) {
        createProvider("sql", true, false);
        queue("find", failure);

        provider.put(60, KEY, "value");

        assertEquals(calls, List.of("find", "persist"));
    }

    @Test(dataProvider = "connectionFailures")
    public void removeDoesNotThrowWhenLookupFailsWithConnectionFailure(Throwable failure) {
        queue("find", failure);

        provider.remove(KEY);

        assertEquals(calls, List.of("find"));
        assertEquals(events("warn").size(), 1, "One line per failed removal");
    }

    @Test(dataProvider = "connectionFailures")
    public void removeDoesNotThrowWhenDeleteFailsWithConnectionFailure(Throwable failure) {
        foundEntity = existingEntity();
        queue("remove", failure);

        provider.remove(KEY);

        assertEquals(calls, List.of("find", "remove"));
        assertEquals(events("warn").size(), 1, "One line per failed removal");
    }

    @Test
    public void removeLogsOneWarningWithRootCauseClassOnly() {
        SQLException rootCause = new SQLException("password=hunter2", "08001");
        queue("find", persistenceFailure(rootCause));

        provider.remove(KEY);

        assertOnlyWarningNamesRootCauseClass("Failed to remove cache entry, database unavailable, cause: {}");
    }

    @Test
    public void removeLogsWarningWhenConnectionFailureHasNoCause() {
        queue("find", new ConnectionException("database unavailable"));

        provider.remove(KEY);

        List<LogEvent> warnings = events("warn");
        assertEquals(warnings.size(), 1);
        assertEquals(warnings.get(0).arguments[0], ConnectionException.class.getName());
    }

    @Test
    public void removeDeletesExistingEntry() {
        foundEntity = existingEntity();

        provider.remove(KEY);

        assertEquals(calls, List.of("find", "remove"));
        assertTrue(events("warn").isEmpty());
    }

    @Test
    public void removeIgnoresMissingEntry() {
        provider.remove(KEY);

        assertEquals(calls, List.of("find"));
        assertTrue(events("warn").isEmpty());
    }

    @Test(dataProvider = "otherFailures")
    public void removeIgnoresFailureThatIsNotAConnectionFailure(Throwable failure) {
        queue("find", failure);

        provider.remove(KEY);

        assertEquals(calls, List.of("find"));
        assertTrue(events("warn").isEmpty(), "Only a connection failure is reported");
    }

    @Test(dataProvider = "nonSqlTypes")
    public void getAndHasKeyTreatConnectionExceptionAsMissWithoutSqlPersistence(String type) {
        createProvider(type, false, false);
        queue("find", new ConnectionException("lookup failed"), new ConnectionException("lookup failed"));

        Object value = provider.get(KEY);
        boolean found = provider.hasKey(KEY);

        assertNull(value);
        assertFalse(found);
        assertTrue(logEvents.isEmpty(), "A miss is not logged");
    }

    @Test(dataProvider = "nonSqlTypes")
    public void putDoesNotThrowOnConnectionExceptionWithoutSqlPersistence(String type) {
        createProvider(type, false, false);
        queue("find", new ConnectionException("lookup failed"));
        queue("persist", new ConnectionException("insert failed"));

        provider.put(60, KEY, "value");

        assertTrue(calls.contains("persist"), "Calls were " + calls);
        assertFalse(events("error").isEmpty(), "The failure must be logged");
    }

    @Test(dataProvider = "nonSqlTypes")
    public void putWithoutSqlPersistenceNeverAttemptsAnUpdate(String type) {
        createProvider(type, false, false);

        provider.put(60, KEY, "value");

        assertFalse(calls.contains("merge"), "Calls were " + calls);
        assertEquals(calls.get(calls.size() - 1), "persist", "Calls were " + calls);
    }

    @Test(dataProvider = "nonSqlTypes")
    public void removeDoesNotLogOnConnectionExceptionWithoutSqlPersistence(String type) {
        createProvider(type, false, false);
        queue("find", new ConnectionException("lookup failed"));

        provider.remove(KEY);

        assertTrue(events("warn").isEmpty());
    }

    @Test
    public void cleanupSwallowsConnectionFailure() {
        queue("removeBatch", new ConnectionException("database unavailable"));

        provider.cleanup(new Date());

        assertEquals(calls, List.of("removeBatch"));
        assertFalse(events("error").isEmpty(), "The failure must be logged");
    }

    private void createProvider(String type, boolean disableUpdateBeforeInsert, boolean deleteExpiredOnGet) {
        persistenceType = type;
        CacheConfiguration cacheConfiguration = new CacheConfiguration();
        NativePersistenceConfiguration nativeConfiguration = new NativePersistenceConfiguration();
        nativeConfiguration.setBaseDn(BASE_DN);
        nativeConfiguration.setDisableAttemptUpdateBeforeInsert(disableUpdateBeforeInsert);
        nativeConfiguration.setDeleteExpiredOnGetRequest(deleteExpiredOnGet);
        cacheConfiguration.setNativePersistenceConfiguration(nativeConfiguration);

        provider = new NativePersistenceCacheProvider();
        provider.configure(cacheConfiguration, entryManager);
        recordLogging(provider);
        provider.create();
        calls.clear();
        logEvents.clear();
    }

    /** Replaces the logger of the provider by one that records what is logged. */
    private void recordLogging(NativePersistenceCacheProvider target) {
        org.slf4j.Logger recordingLogger = (org.slf4j.Logger) Proxy.newProxyInstance(
                org.slf4j.Logger.class.getClassLoader(), new Class<?>[] { org.slf4j.Logger.class },
                (proxy, method, args) -> {
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (args != null && args.length > 0 && args[0] instanceof String) {
                        logEvents.add(new LogEvent(method.getName(), (String) args[0],
                                Arrays.copyOfRange(args, 1, args.length)));
                    }
                    return null;
                });
        // The provider gets its logger by injection and has no setter; reflection avoids a test-only API.
        try {
            Field logField = NativePersistenceCacheProvider.class.getDeclaredField("log");
            logField.setAccessible(true);
            logField.set(target, recordingLogger);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Cannot replace the logger of the provider", ex);
        }
    }

    private void queue(String call, Object... results) {
        outcomes.computeIfAbsent(call, name -> new LinkedList<>()).addAll(Arrays.asList(results));
    }

    private Object answer(String call, Object defaultResult) throws Throwable {
        calls.add(call);
        LinkedList<Object> queued = outcomes.get(call);
        if (queued == null || queued.isEmpty()) {
            return defaultResult;
        }
        Object outcome = queued.removeFirst();
        if (outcome instanceof Throwable) {
            throw (Throwable) outcome;
        }
        return outcome;
    }

    private List<LogEvent> events(String level) {
        List<LogEvent> matching = new ArrayList<>();
        for (LogEvent event : logEvents) {
            if (event.level.equals(level)) {
                matching.add(event);
            }
        }
        return matching;
    }

    private static EntryPersistenceException persistenceFailure(Throwable cause) {
        return new EntryPersistenceException("failed", new RuntimeException(cause));
    }

    private static EntryPersistenceException duplicateEntry() {
        return new EntryPersistenceException("failed", new DuplicateEntryException("uuid=1," + BASE_DN));
    }

    private static NativePersistenceCacheEntity existingEntity() {
        NativePersistenceCacheEntity entity = new NativePersistenceCacheEntity();
        entity.setDn("uuid=1," + BASE_DN);
        entity.setExpirationDate(new Date(System.currentTimeMillis() + 60_000));
        return entity;
    }

    private static NativePersistenceCacheEntity expiredEntity() {
        NativePersistenceCacheEntity entity = new NativePersistenceCacheEntity();
        entity.setDn("uuid=1," + BASE_DN);
        entity.setExpirationDate(new Date(System.currentTimeMillis() - 60_000));
        entity.setDeletable(true);
        return entity;
    }

    /** The only log event is a warning that names the class of the SQLException and holds no key or message. */
    private void assertOnlyWarningNamesRootCauseClass(String expectedFormat) {
        List<LogEvent> warnings = events("warn");
        assertEquals(warnings.size(), 1);
        LogEvent warning = warnings.get(0);
        assertEquals(warning.format, expectedFormat);
        assertEquals(warning.arguments.length, 1, "No exception object: no stack trace");
        assertEquals(warning.arguments[0], SQLException.class.getName());
        assertFalse(warning.format.contains(KEY));
        for (Object argument : warning.arguments) {
            assertFalse(argument instanceof Throwable);
            assertFalse(String.valueOf(argument).contains(KEY));
            assertFalse(String.valueOf(argument).contains(NativePersistenceCacheProvider.hashKey(KEY)));
            assertFalse(String.valueOf(argument).contains("hunter2"));
        }
        assertFalse(warning.format.contains("hunter2"));
        assertEquals(logEvents.size(), 1, "Nothing else may be logged");
    }

    /** A connection failure is reported as it is; any other failure is wrapped once, keeping the original as cause. */
    private static void assertReportsFailure(Throwable thrown, Throwable failure) {
        if (failure instanceof ConnectionException) {
            assertSame(thrown, failure, "A connection failure must not be wrapped again");
        } else {
            assertEquals(thrown.getMessage(), "Native persistence cache database unavailable");
            assertSame(thrown.getCause(), failure);
        }
        assertTrue(thrown instanceof ConnectionException);
    }

    private static final class LogEvent {
        private final String level;
        private final String format;
        private final Object[] arguments;

        LogEvent(String level, String format, Object[] arguments) {
            this.level = level;
            this.format = format;
            this.arguments = arguments;
        }
    }
}
