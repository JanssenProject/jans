/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

import org.apache.commons.lang3.SerializationUtils;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.TransactionCallback;
import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.Version;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.VersionMismatchException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.model.base.Entry;
import io.jans.orm.search.filter.Filter;

/**
 * Test double of a SQL {@link PersistenceEntryManager}: entries are stored as serialized copies, {@code @Version}
 * fields get compare-and-set semantics, a duplicate DN fails like a primary-key violation, and
 * {@code executeInTransaction} is serializable (one transaction at a time) and rolls back every write when the callback
 * throws. A write hook can inject faults at named points ({@code persist}, {@code update}).
 */
final class InMemoryEntryManager {

    private final Map<String, Entry> rows = new LinkedHashMap<>();
    private final ReentrantLock transactionLock = new ReentrantLock(true);
    private final ThreadLocal<Boolean> inTransaction = ThreadLocal.withInitial(() -> false);
    private volatile BiConsumer<String, Object> writeHook = (operation, entry) -> { };
    private volatile boolean transactional = true;

    private final PersistenceEntryManager mock = mock(PersistenceEntryManager.class);

    InMemoryEntryManager() {
        lenient().when(mock.isTransactionSupported(anyString())).thenAnswer(invocation -> transactional);
        lenient().when(mock.isTransactionSupported(anyString(), anyString())).thenAnswer(invocation -> transactional);
        lenient().when(mock.contains(anyString(), any())).thenAnswer(invocation -> contains(invocation.getArgument(0)));
        lenient().when(mock.find(any(Class.class), any())).thenAnswer(invocation -> find(invocation.getArgument(1)));
        lenient().when(mock.findForUpdate(any(Class.class), any())).thenAnswer(invocation -> {
            if (!inTransaction.get()) {
                throw new IllegalStateException("findForUpdate requires an active transaction");
            }
            return findOrNull(invocation.getArgument(1));
        });
        lenient().when(mock.executeInTransaction(anyString(), any())).thenAnswer(invocation -> executeInTransaction(invocation.getArgument(1)));
        lenient().when(mock.findEntries(anyString(), any(Class.class), any(Filter.class)))
                .thenAnswer(invocation -> findEntries(invocation.getArgument(0), invocation.getArgument(2)));
        lenient().when(mock.findEntries(anyString(), any(Class.class), any(Filter.class), anyInt()))
                .thenAnswer(invocation -> findEntries(invocation.getArgument(0), invocation.getArgument(2)));
        lenient().doAnswer(invocation -> {
            persist(invocation.getArgument(0));
            return null;
        }).when(mock).persist(any());
        lenient().doAnswer(invocation -> {
            updateWithVersion(invocation.getArgument(0));
            return null;
        }).when(mock).updateWithVersion(any());
    }

    PersistenceEntryManager getMock() {
        return mock;
    }

    void setTransactional(boolean transactional) {
        this.transactional = transactional;
    }

    void setWriteHook(BiConsumer<String, Object> writeHook) {
        this.writeHook = writeHook;
    }

    synchronized int size() {
        return rows.size();
    }

    synchronized <T> List<T> all(Class<T> entryClass) {
        List<T> result = new ArrayList<>();
        for (Entry entry : rows.values()) {
            if (entryClass.isInstance(entry)) {
                result.add(entryClass.cast(SerializationUtils.clone(entry)));
            }
        }
        return result;
    }

    synchronized <T> T get(String dn, Class<T> entryClass) {
        Entry entry = rows.get(dn);
        return entry == null ? null : entryClass.cast(SerializationUtils.clone(entry));
    }

    /**
     * Writes a row directly, bypassing version checks (test setup).
     */
    synchronized void put(Entry entry) {
        rows.put(entry.getDn(), SerializationUtils.clone(entry));
    }

    private Object executeInTransaction(TransactionCallback<?> callback) {
        if (inTransaction.get()) {
            return run(callback);
        }
        transactionLock.lock();
        Map<String, Entry> snapshot;
        synchronized (this) {
            snapshot = new LinkedHashMap<>();
            for (Map.Entry<String, Entry> row : rows.entrySet()) {
                snapshot.put(row.getKey(), SerializationUtils.clone(row.getValue()));
            }
        }
        inTransaction.set(true);
        try {
            return run(callback);
        } catch (RuntimeException | Error e) {
            synchronized (this) {
                rows.clear();
                rows.putAll(snapshot);
            }
            throw e;
        } finally {
            inTransaction.set(false);
            transactionLock.unlock();
        }
    }

    private static Object run(TransactionCallback<?> callback) {
        try {
            return callback.doInTransaction();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new EntryPersistenceException("Transaction failed and was rolled back", e);
        }
    }

    private synchronized boolean contains(String dn) {
        return rows.containsKey(dn);
    }

    private synchronized Object find(Object dn) {
        Entry entry = rows.get(String.valueOf(dn));
        if (entry == null) {
            throw new EntryPersistenceException("Failed to find entry: " + dn);
        }
        return SerializationUtils.clone(entry);
    }

    private synchronized Object findOrNull(Object dn) {
        Entry entry = rows.get(String.valueOf(dn));
        return entry == null ? null : SerializationUtils.clone(entry);
    }

    private void persist(Object object) {
        writeHook.accept("persist", object);
        Entry entry = (Entry) object;
        synchronized (this) {
            if (rows.containsKey(entry.getDn())) {
                throw new EntryPersistenceException("Failed to persist entry: " + entry.getDn(),
                        new DuplicateEntryException(entry.getDn(), "Entry already exists: " + entry.getDn(), null));
            }
            Field versionField = versionField(entry.getClass());
            if (versionField != null && readLong(versionField, entry) == null) {
                writeLong(versionField, entry, 0L);
            }
            rows.put(entry.getDn(), SerializationUtils.clone(entry));
        }
    }

    private void updateWithVersion(Object object) {
        writeHook.accept("update", object);
        Entry entry = (Entry) object;
        synchronized (this) {
            Entry stored = rows.get(entry.getDn());
            if (stored == null) {
                throw new EntryPersistenceException("Failed to update entry: " + entry.getDn());
            }
            Field versionField = versionField(entry.getClass());
            Long expected = readLong(versionField, entry);
            Long current = readLong(versionField, stored);
            if (!Objects.equals(expected, current)) {
                throw new VersionMismatchException(entry.getDn(), expected);
            }
            writeLong(versionField, entry, current + 1);
            rows.put(entry.getDn(), SerializationUtils.clone(entry));
        }
    }

    private synchronized List<Object> findEntries(String baseDn, Filter filter) {
        List<Object> result = new ArrayList<>();
        for (Entry entry : rows.values()) {
            if (!entry.getDn().endsWith(baseDn)) {
                continue;
            }
            if (filter == null || Objects.equals(String.valueOf(attributeValue(entry, filter.getAttributeName())),
                    String.valueOf(filter.getAssertionValue()))) {
                result.add(SerializationUtils.clone(entry));
            }
        }
        return result;
    }

    private static Object attributeValue(Object entry, String attributeName) {
        for (Class<?> type = entry.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                AttributeName name = field.getAnnotation(AttributeName.class);
                if (name != null && name.name().equalsIgnoreCase(attributeName)) {
                    try {
                        field.setAccessible(true);
                        return field.get(entry);
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
        return null;
    }

    private static Field versionField(Class<?> entryClass) {
        for (Class<?> type = entryClass; type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.isAnnotationPresent(Version.class)) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        return null;
    }

    private static Long readLong(Field field, Object entry) {
        try {
            return field == null ? null : (Long) field.get(entry);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void writeLong(Field field, Object entry, Long value) {
        try {
            field.set(entry, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
