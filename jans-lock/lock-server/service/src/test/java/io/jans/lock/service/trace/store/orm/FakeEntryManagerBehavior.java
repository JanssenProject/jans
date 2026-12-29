/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store.orm;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.mockito.invocation.InvocationOnMock;

import io.jans.lock.model.trace.entity.TracePolicyReleaseEntry;
import io.jans.lock.model.trace.entity.TraceRecordEntry;
import io.jans.lock.model.trace.entity.TraceRecordRetentionEntry;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.DataEntry;
import io.jans.orm.annotation.Version;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.VersionMismatchException;
import io.jans.orm.model.PagedResult;
import io.jans.orm.model.SortOrder;
import io.jans.orm.model.base.BaseEntry;
import io.jans.orm.search.filter.Filter;

/**
 * A map-backed stand-in for {@link PersistenceEntryManager} that emulates enough of a SQL backend's
 * behavior for {@code OrmTraceStore} to be exercised by the shared {@code TraceStoreContractTest}
 * suite: {@code contains}, {@code persist} (throwing
 * {@link EntryPersistenceException} with an ORM {@code DuplicateEntryException} cause on a duplicate
 * DN, exactly like SQL), {@code find} (throwing when the DN is absent; returns a
 * defensive copy, like a real backend deserializing a fresh row, so a caller mutating the found
 * entity never aliases the stored state before a subsequent CAS check), {@code merge},
 * {@code updateWithVersion} (compare-and-swaps the entity's {@code @Version} field against
 * the stored value, throwing {@link VersionMismatchException} on a mismatch), {@code findEntries},
 * {@code findPagedEntries} and {@code countEntries} — evaluating {@code AND}/{@code OR}/
 * {@code EQUALITY} (including the {@code multiValued()} marker used for
 * {@code jansTraceCapKeys}/{@code jansTraceTokenKeys}/{@code jansTraceIdxKeys}) and {@code LESS_OR_EQUAL} filters by
 * reflecting on each entity's {@code @AttributeName} fields, and applying the entity's
 * {@code @DataEntry} default sort before any {@code limit}, as the SQL backend does. The atomic
 * batch API is emulated too: {@code persistBatch} stores every entry or none and reports the first
 * duplicate DN like SQL, {@code findByDns} returns copies of the found entries.
 *
 * <p>Not a general-purpose ORM fake: it only supports the filter shapes and method overloads
 * {@code OrmTraceStore} actually issues.
 *
 * @author Yuriy Movchan
 */
final class FakeEntryManagerBehavior {

	private static final Map<Class<?>, Map<String, Field>> ATTRIBUTE_CACHE = new ConcurrentHashMap<>();

	/** Partial entity classes, mapped to the entity class whose rows they read and update. */
	private static final Map<Class<?>, Class<?>> PROJECTIONS = new HashMap<>();

	static {
		PROJECTIONS.put(TraceRecordRetentionEntry.class, TraceRecordEntry.class);
	}

	private final Map<Class<?>, Map<String, Object>> storesByClass = new HashMap<>();

	private static final Map<PersistenceEntryManager, FakeEntryManagerBehavior> BY_MOCK = new ConcurrentHashMap<>();

	private final PersistenceEntryManager mock = mock(PersistenceEntryManager.class);

	private int pendingVersionConflicts;

	private boolean caseInsensitiveDomain;

	private Runnable afterPolicyBatch;

	private boolean atomicBatchSupported = true;

	/** Like {@link #create()}, but the manager has no atomic batch, as on a non-SQL backend. */
	static PersistenceEntryManager createWithoutAtomicBatch() {
		FakeEntryManagerBehavior behavior = new FakeEntryManagerBehavior();
		behavior.atomicBatchSupported = false;
		BY_MOCK.put(behavior.mock, behavior);
		return behavior.mock;
	}

	static void afterNextPolicyBatch(PersistenceEntryManager manager, Runnable action) {
		BY_MOCK.get(manager).afterPolicyBatch = action;
	}

	private Consumer<Object> concurrentWriter;

	private FakeEntryManagerBehavior() {
		wire();
	}

	/**
	 * Like {@link #create()}, but equality on {@code jansTraceDomainId} ignores case, as a
	 * case-insensitive database collation does.
	 */
	static PersistenceEntryManager createCaseInsensitiveDomain() {
		FakeEntryManagerBehavior behavior = new FakeEntryManagerBehavior();
		behavior.caseInsensitiveDomain = true;
		BY_MOCK.put(behavior.mock, behavior);
		return behavior.mock;
	}

	static PersistenceEntryManager create() {
		FakeEntryManagerBehavior behavior = new FakeEntryManagerBehavior();
		BY_MOCK.put(behavior.mock, behavior);
		return behavior.mock;
	}

	/**
	 * Makes the next {@code count} {@code updateWithVersion} calls lose a race: each first lets
	 * {@code writer} change the stored entry, bumps its version, then throws
	 * {@link VersionMismatchException}.
	 */
	static void injectVersionConflicts(PersistenceEntryManager manager, int count, Consumer<Object> writer) {
		FakeEntryManagerBehavior behavior = BY_MOCK.get(manager);
		behavior.pendingVersionConflicts = count;
		behavior.concurrentWriter = writer;
	}

	private Map<String, Object> storeFor(Class<?> entryClass) {
		return storesByClass.computeIfAbsent(PROJECTIONS.getOrDefault(entryClass, entryClass),
				c -> new LinkedHashMap<>());
	}

	private static boolean isProjection(Class<?> entryClass) {
		return PROJECTIONS.containsKey(entryClass);
	}

	/**
	 * Like a backend reading a row through a partial entity class: a new instance of {@code targetClass}
	 * with the DN and every attribute it declares, copied by attribute name from the stored entry.
	 */
	@SuppressWarnings("unchecked")
	private static <T> T project(Object stored, Class<T> targetClass) {
		try {
			T projection = targetClass.getDeclaredConstructor().newInstance();
			((BaseEntry) projection).setDn(dnOf(stored));
			Map<String, Field> source = attributesOf(stored.getClass());
			for (Map.Entry<String, Field> target : attributesOf(targetClass).entrySet()) {
				Field from = source.get(target.getKey());
				Object value = from == null ? null : from.get(stored);
				target.getValue().set(projection, value instanceof List ? new ArrayList<>((List<Object>) value) : value);
			}
			return projection;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Failed to project " + stored.getClass() + " to " + targetClass, e);
		}
	}

	/*
	 * Like the ORM merge of a partial entity class: every attribute the class declares and does not mark
	 * ignoreDuringUpdate is written, a null value clears it, and every other attribute is kept.
	 */
	private void updateProjectionWithVersion(Object entity, Map<String, Object> store, String dn)
			throws ReflectiveOperationException {
		Object current = store.get(dn);
		if (current == null) {
			throw new EntryPersistenceException("No such entry: " + dn);
		}
		Field storedVersion = versionFieldOrNull(current.getClass());
		Field projectionVersion = versionFieldOrNull(entity.getClass());
		if (pendingVersionConflicts > 0) {
			pendingVersionConflicts--;
			concurrentWriter.accept(current);
			Long racedVersion = (Long) storedVersion.get(current);
			storedVersion.set(current, (racedVersion == null ? 0L : racedVersion) + 1);
			throw new VersionMismatchException(dn, (Long) projectionVersion.get(entity));
		}
		Long expected = (Long) projectionVersion.get(entity);
		Long storedValue = (Long) storedVersion.get(current);
		long stored = storedValue == null ? 0L : storedValue;
		if (expected == null || expected.longValue() != stored) {
			throw new VersionMismatchException(dn, expected);
		}
		Object updated = shallowCopy(current);
		Map<String, Field> target = attributesOf(current.getClass());
		for (Field field : entity.getClass().getDeclaredFields()) {
			AttributeName annotation = field.getAnnotation(AttributeName.class);
			if (annotation == null || annotation.ignoreDuringUpdate()) {
				continue;
			}
			String name = annotation.name().isEmpty() ? field.getName() : annotation.name();
			field.setAccessible(true);
			target.get(name).set(updated, field.get(entity));
		}
		storedVersion.set(updated, stored + 1);
		projectionVersion.set(entity, stored + 1);
		store.put(dn, updated);
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	private void wire() {
		when(mock.getPersistenceType(anyString())).thenReturn(PersistenceEntryManager.PERSITENCE_TYPES.sql.name());

		when(mock.contains(anyString(), any(Class.class)))
				.thenAnswer(inv -> storeFor(inv.getArgument(1)).containsKey((String) inv.getArgument(0)));

		doAnswer(inv -> {
			Object entity = inv.getArgument(0);
			String dn = dnOf(entity);
			Map<String, Object> store = storeFor(entity.getClass());
			if (store.containsKey(dn)) {
				// Like SQL: the ORM DuplicateEntryException is the cause of the EntryPersistenceException
				throw new EntryPersistenceException("Failed to persist entry: '" + dn + "'",
						new io.jans.orm.exception.operation.DuplicateEntryException(dn));
			}
			initVersionIfNeeded(entity);
			store.put(dn, entity);
			return null;
		}).when(mock).persist(any());

		doAnswer(inv -> {
			Object entity = inv.getArgument(0);
			String dn = dnOf(entity);
			Map<String, Object> store = storeFor(entity.getClass());
			if (!store.containsKey(dn)) {
				throw new EntryPersistenceException("No such entry: " + dn);
			}
			store.put(dn, entity);
			return null;
		}).when(mock).merge(any());

		when(mock.remove(anyString(), any(Class.class), any(Filter.class), anyInt())).thenAnswer(inv -> {
			List<Object> matched = matchAll(inv, (Integer) inv.getArgument(3));
			Map<String, Object> store = storeFor(inv.getArgument(1));
			store.values().removeAll(matched);
			return matched.size();
		});

		doAnswer(inv -> {
			Object entity = inv.getArgument(0);
			String dn = dnOf(entity);
			Class<?> entryClass = entity.getClass();
			Map<String, Object> store = storeFor(entryClass);
			if (isProjection(entryClass)) {
				updateProjectionWithVersion(entity, store, dn);
				return null;
			}
			Object current = store.get(dn);
			if (current == null) {
				throw new EntryPersistenceException("No such entry: " + dn);
			}
			Field versionField = versionFieldOrNull(entryClass);
			if (versionField == null) {
				throw new UnsupportedOperationException(
						"FakeEntryManagerBehavior: no @Version field on " + entryClass);
			}
			if (pendingVersionConflicts > 0) {
				pendingVersionConflicts--;
				concurrentWriter.accept(current);
				Long racedVersion = (Long) versionField.get(current);
				versionField.set(current, (racedVersion == null ? 0L : racedVersion) + 1);
				throw new VersionMismatchException(dn, (Long) versionField.get(entity));
			}
			Long expected = (Long) versionField.get(entity);
			Long storedVersion = (Long) versionField.get(current);
			long storedValue = storedVersion == null ? 0L : storedVersion;
			if (expected == null || expected.longValue() != storedValue) {
				throw new VersionMismatchException(dn, expected);
			}
			long newVersion = storedValue + 1;
			versionField.set(entity, newVersion);
			store.put(dn, entity);
			return null;
		}).when(mock).updateWithVersion(any());

		when(mock.find(anyString(), any(Class.class), any())).thenAnswer(inv -> {
			String dn = inv.getArgument(0);
			Class<?> entryClass = inv.getArgument(1);
			Object entity = storeFor(entryClass).get(dn);
			if (entity == null) {
				throw new EntryPersistenceException("No such entry: " + dn);
			}
			// A defensive copy, like a real backend deserializing a fresh row: without it, a caller
			// mutating the found entity before updateWithVersion would alias the very state the CAS
			// check above is supposed to compare against.
			return isProjection(entryClass) ? project(entity, entryClass) : shallowCopy(entity);
		});

		when(mock.findEntries(anyString(), any(Class.class), any(Filter.class)))
				.thenAnswer(inv -> readCopies(matchAll(inv, -1), inv.getArgument(1)));
		when(mock.findEntries(anyString(), any(Class.class), any(Filter.class), anyInt()))
				.thenAnswer(inv -> readCopies(matchAll(inv, (Integer) inv.getArgument(3)), inv.getArgument(1)));
		when(mock.findEntries(anyString(), any(Class.class), any(Filter.class), any(String[].class)))
				.thenAnswer(inv -> readCopies(matchAll(inv, -1), inv.getArgument(1)));

		when(mock.findPagedEntries(anyString(), any(Class.class), any(Filter.class), any(), anyString(),
				any(SortOrder.class), anyInt(), anyInt(), anyInt())).thenAnswer(inv -> pagedAnswer(inv, true));

		when(mock.findEntries(anyString(), any(Class.class), any(Filter.class), any(), anyString(),
				any(SortOrder.class), anyInt(), anyInt(), anyInt()))
				.thenAnswer(inv -> ((PagedResult) pagedAnswer(inv, false)).getEntries());

		when(mock.countEntries(anyString(), any(Class.class), any(Filter.class)))
				.thenAnswer(inv -> matchAll(inv, -1).size());

		when(mock.isAtomicBatchSupported()).thenAnswer(inv -> atomicBatchSupported);
		when(mock.isAtomicBatchSupported(anyString())).thenAnswer(inv -> atomicBatchSupported);

		doAnswer(inv -> {
			if (!atomicBatchSupported) {
				throw new io.jans.orm.exception.UnsupportedOperationException("persistBatch is not supported");
			}
			List<Object> entries = inv.getArgument(0);
			// Like the SQL transaction: the first duplicate DN (stored or earlier in the batch) rolls back everything
			Map<Class<?>, java.util.Set<String>> batchDns = new HashMap<>();
			for (Object entity : entries) {
				String dn = dnOf(entity);
				if (storeFor(entity.getClass()).containsKey(dn)
						|| !batchDns.computeIfAbsent(entity.getClass(), c -> new java.util.HashSet<>()).add(dn)) {
					throw new EntryPersistenceException("Failed to persist batch of " + entries.size() + " entries",
							new io.jans.orm.exception.operation.DuplicateEntryException(dn));
				}
			}
			for (Object entity : entries) {
				initVersionIfNeeded(entity);
				storeFor(entity.getClass()).put(dnOf(entity), entity);
			}
			return null;
		}).when(mock).persistBatch(any());

		when(mock.findByDns(any(Class.class), any())).thenAnswer(inv -> {
			Class<?> entryClass = inv.getArgument(0);
			java.util.Collection<String> dns = inv.getArgument(1);
			Map<String, Object> result = new LinkedHashMap<>();
			for (String dn : dns) {
				Object entity = storeFor(entryClass).get(dn);
				if (entity != null && !result.containsKey(dn)) {
					result.put(dn, shallowCopy(entity));
				}
			}
			return result;
		});
	}

	/**
	 * Like {@code SqlEntryManager.findEntriesImpl}: the entity's {@code @DataEntry} default sort
	 * ({@code sortByName}, falling back to {@code sortBy}) is applied inside the query, i.e.
	 * before {@code limit} truncates the result.
	 */
	/**
	 * Policy release reads return copies, like a real backend reading fresh rows, so a caller that
	 * changes a found release cannot also change the stored one. Other entry types keep returning
	 * the stored instances the existing tests rely on.
	 */
	private static List<Object> readCopies(List<Object> matched, Class<?> entryClass) {
		List<Object> result = new ArrayList<>(matched.size());
		for (Object entity : matched) {
			if (isProjection(entryClass)) {
				result.add(project(entity, entryClass));
			} else {
				result.add(entity instanceof TracePolicyReleaseEntry ? shallowCopy(entity) : entity);
			}
		}
		return result;
	}

	private List<Object> matchAll(InvocationOnMock inv, int limit) {
		String baseDn = inv.getArgument(0);
		Class<?> entryClass = inv.getArgument(1);
		Filter filter = inv.getArgument(2);
		List<Object> matched = new ArrayList<>();
		for (Map.Entry<String, Object> entry : storeFor(entryClass).entrySet()) {
			if (underBase(entry.getKey(), baseDn) && matches(filter, entry.getValue())) {
				matched.add(entry.getValue());
			}
		}
		matched.sort(defaultSortComparator(entryClass));
		if (limit > 0 && matched.size() > limit) {
			return new ArrayList<>(matched.subList(0, limit));
		}
		return matched;
	}

	private static Comparator<Object> defaultSortComparator(Class<?> entryClass) {
		Comparator<Object> comparator = (a, b) -> 0;
		for (String attributeName : defaultSortAttributes(entryClass)) {
			comparator = comparator.thenComparing((a, b) -> compare(attrValue(a, attributeName), attrValue(b, attributeName)));
		}
		return comparator;
	}

	private static String[] defaultSortAttributes(Class<?> entryClass) {
		DataEntry dataEntry = entryClass.getAnnotation(DataEntry.class);
		if (dataEntry == null) {
			return new String[0];
		}
		return dataEntry.sortByName().length > 0 ? dataEntry.sortByName() : dataEntry.sortBy();
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	private Object pagedAnswer(InvocationOnMock inv, boolean applyDefaultSort) {
		String baseDn = inv.getArgument(0);
		Class<?> entryClass = inv.getArgument(1);
		Filter filter = inv.getArgument(2);
		String sortBy = inv.getArgument(4);
		SortOrder sortOrder = inv.getArgument(5);
		int start = inv.getArgument(6);
		int count = inv.getArgument(7);

		List<Object> matched = new ArrayList<>();
		for (Map.Entry<String, Object> entry : storeFor(entryClass).entrySet()) {
			if (underBase(entry.getKey(), baseDn) && matches(filter, entry.getValue())) {
				matched.add(entry.getValue());
			}
		}
		// SQL puts the requested sort first; findPagedEntries appends the entity default sort, findEntries does not.
		Comparator<Object> requested = (a, b) -> {
			int cmp = compare(attrValue(a, sortBy), attrValue(b, sortBy));
			return sortOrder == SortOrder.DESCENDING ? -cmp : cmp;
		};
		matched.sort(applyDefaultSort ? requested.thenComparing(defaultSortComparator(entryClass)) : requested);

		int total = matched.size();
		int from = Math.min(Math.max(start, 0), total);
		int to = Math.min(from + Math.max(count, 0), total);
		List<Object> page = matched.subList(from, to);

		PagedResult result = new PagedResult();
		result.setStart(start);
		result.setTotalEntriesCount(total);
		result.setEntriesCount(page.size());
		result.setEntries(isProjection(entryClass) ? readCopies(page, entryClass) : new ArrayList<>(page));
		if (count == 100 && afterPolicyBatch != null) {
			Runnable action = afterPolicyBatch;
			afterPolicyBatch = null;
			action.run();
		}
		return result;
	}

	private static boolean underBase(String dn, String baseDn) {
		return dn.equals(baseDn) || dn.endsWith("," + baseDn);
	}

	private static String dnOf(Object entity) {
		return ((BaseEntry) entity).getDn();
	}

	private boolean matches(Filter filter, Object entity) {
		switch (filter.getType()) {
		case NOT:
			return !matches(filter.getFilters()[0], entity);
		case AND:
			for (Filter sub : filter.getFilters()) {
				if (!matches(sub, entity)) {
					return false;
				}
			}
			return true;
		case OR:
			for (Filter sub : filter.getFilters()) {
				if (matches(sub, entity)) {
					return true;
				}
			}
			return false;
		case EQUALITY:
			return matchesEquality(filter, entity);
		case LESS_OR_EQUAL:
			return matchesLessOrEqual(filter, entity);
		case GREATER_OR_EQUAL:
			return matchesGreaterOrEqual(filter, entity);
		default:
			throw new UnsupportedOperationException("FakeEntryManagerBehavior does not support: " + filter.getType());
		}
	}

	private boolean matchesEquality(Filter filter, Object entity) {
		Object attrValue = attrValue(entity, filter.getAttributeName());
		Object expected = filter.getAssertionValue();
		if (Boolean.TRUE.equals(filter.getMultiValued())) {
			if (!(attrValue instanceof List)) {
				return false;
			}
			for (Object value : (List<?>) attrValue) {
				if (String.valueOf(value).equals(String.valueOf(expected))) {
					return true;
				}
			}
			return false;
		}
		if (caseInsensitiveDomain && "jansTraceDomainId".equals(filter.getAttributeName())) {
			return attrValue != null && String.valueOf(attrValue).equalsIgnoreCase(String.valueOf(expected));
		}
		return attrValue != null && String.valueOf(attrValue).equals(String.valueOf(expected));
	}

	private static boolean matchesLessOrEqual(Filter filter, Object entity) {
		Object attrValue = attrValue(entity, filter.getAttributeName());
		return attrValue != null && compareRange(attrValue, filter.getAssertionValue()) <= 0;
	}

	private static boolean matchesGreaterOrEqual(Filter filter, Object entity) {
		Object attrValue = attrValue(entity, filter.getAttributeName());
		return attrValue != null && compareRange(attrValue, filter.getAssertionValue()) >= 0;
	}

	private static int compareRange(Object actual, Object expected) {
		if (actual instanceof Number && expected instanceof Number) {
			return Long.compare(((Number) actual).longValue(), ((Number) expected).longValue());
		}
		return String.valueOf(actual).compareTo(String.valueOf(expected));
	}

	@SuppressWarnings("unchecked")
	private static int compare(Object a, Object b) {
		if (a == null && b == null) {
			return 0;
		}
		if (a == null) {
			return -1;
		}
		if (b == null) {
			return 1;
		}
		if (a instanceof Comparable) {
			return ((Comparable<Object>) a).compareTo(b);
		}
		return String.valueOf(a).compareTo(String.valueOf(b));
	}

	private static Object attrValue(Object entity, String attributeName) {
		Field field = attributesOf(entity.getClass()).get(attributeName);
		if (field == null) {
			throw new IllegalArgumentException(
					"FakeEntryManagerBehavior has no @AttributeName '" + attributeName + "' on " + entity.getClass());
		}
		try {
			return field.get(entity);
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Map<String, Field> attributesOf(Class<?> entryClass) {
		return ATTRIBUTE_CACHE.computeIfAbsent(entryClass, c -> {
			Map<String, Field> map = new HashMap<>();
			for (Field field : c.getDeclaredFields()) {
				AttributeName annotation = field.getAnnotation(AttributeName.class);
				if (annotation != null) {
					String name = annotation.name().isEmpty() ? field.getName() : annotation.name();
					field.setAccessible(true);
					map.put(name, field);
				}
			}
			return map;
		});
	}

	// -- @Version support (compare-and-swap) -------------------------------------------

	private static Field versionFieldOrNull(Class<?> entryClass) {
		for (Field field : entryClass.getDeclaredFields()) {
			if (field.isAnnotationPresent(Version.class)) {
				field.setAccessible(true);
				return field;
			}
		}
		return null;
	}

	private static void initVersionIfNeeded(Object entity) {
		Field versionField = versionFieldOrNull(entity.getClass());
		if (versionField == null) {
			return;
		}
		try {
			if (versionField.get(entity) == null) {
				versionField.set(entity, 0L);
			}
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * A shallow field-for-field copy of a jans-orm entity (walking every declared field, including
	 * inherited ones such as {@code BaseEntry.dn}), so {@code find()} can hand back a fresh object
	 * per call instead of the live reference held in {@link #storesByClass} -- the same separation
	 * a real backend gets for free by deserializing each row anew.
	 */
	@SuppressWarnings("unchecked")
	private static <T> T shallowCopy(T source) {
		try {
			T copy = (T) source.getClass().getDeclaredConstructor().newInstance();
			for (Class<?> c = source.getClass(); c != null; c = c.getSuperclass()) {
				for (Field field : c.getDeclaredFields()) {
					if (Modifier.isStatic(field.getModifiers())) {
						continue;
					}
					field.setAccessible(true);
					field.set(copy, field.get(source));
				}
			}
			return copy;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Failed to copy " + source.getClass(), e);
		}
	}

}
