/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.sql.SQLException;
import java.util.List;

import org.mockito.ArgumentCaptor;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.orm.event.DeleteNotifier;
import io.jans.orm.exception.EntryDeleteException;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.EntryNotFoundException;
import io.jans.orm.exception.operation.PersistenceException;
import io.jans.orm.model.AttributeData;
import io.jans.orm.model.AttributeDataModification;
import io.jans.orm.model.AttributeDataModification.AttributeModificationType;
import io.jans.orm.sql.operation.SqlOperationService;
import io.jans.orm.sql.operation.impl.SqlConnectionProvider;

public class SqlEntryManagerTest {

	private static final String DN = "uid=1,ou=test,o=jans";
	private static final String[] OBJECT_CLASSES = { "jansTest" };

	private SqlOperationService operationService;
	private DeleteNotifier subscriber;
	private SqlEntryManager entryManager;

	@BeforeMethod
	public void setUp() {
		operationService = mock(SqlOperationService.class);
		when(operationService.getConnectionProvider()).thenReturn(mock(SqlConnectionProvider.class));
		subscriber = mock(DeleteNotifier.class);

		entryManager = new SqlEntryManager(operationService);
		entryManager.addDeleteSubscriber(subscriber);
	}

	@Test
	public void removeByDn_notifiesAfterRemoveOnlyWhenTheRemovalCommits() throws Exception {
		ArgumentCaptor<Runnable> afterCommit = ArgumentCaptor.forClass(Runnable.class);

		entryManager.removeByDn(DN, OBJECT_CLASSES);

		verify(subscriber).onBeforeRemove(DN, OBJECT_CLASSES);
		verify(operationService).delete(anyString(), eq("jansTest"));
		verify(operationService).runAfterCommit(afterCommit.capture());
		verify(subscriber, never()).onAfterRemove(any(), any());

		afterCommit.getValue().run();

		verify(subscriber).onAfterRemove(DN, OBJECT_CLASSES);
	}

	@Test
	public void removeRecursivelyFromDn_notifiesAfterRemoveOnlyWhenTheRemovalCommits() throws Exception {
		ArgumentCaptor<Runnable> afterCommit = ArgumentCaptor.forClass(Runnable.class);

		entryManager.removeRecursivelyFromDn(DN, OBJECT_CLASSES);

		verify(operationService).deleteRecursively(anyString(), eq("jansTest"));
		verify(operationService).runAfterCommit(afterCommit.capture());
		verify(subscriber, never()).onAfterRemove(any(), any());

		afterCommit.getValue().run();

		verify(subscriber).onAfterRemove(DN, OBJECT_CLASSES);
	}

	@Test
	public void removeByDn_callerChangesObjectClassesBeforeCommit_notifiesRemovedObjectClasses() throws Exception {
		ArgumentCaptor<Runnable> afterCommit = ArgumentCaptor.forClass(Runnable.class);
		String[] objectClasses = { "jansTest" };

		entryManager.removeByDn(DN, objectClasses);
		objectClasses[0] = "jansOther";
		verify(operationService).runAfterCommit(afterCommit.capture());
		afterCommit.getValue().run();

		ArgumentCaptor<String[]> notified = ArgumentCaptor.forClass(String[].class);
		verify(subscriber).onAfterRemove(eq(DN), notified.capture());
		assertEquals(notified.getValue(), new String[] { "jansTest" });
	}

	@Test
	public void removeByDn_withoutTransaction_notifiesImmediately() {
		doAnswer(invocation -> {
			((Runnable) invocation.getArgument(0)).run();
			return null;
		}).when(operationService).runAfterCommit(any());

		entryManager.removeByDn(DN, OBJECT_CLASSES);

		verify(subscriber).onAfterRemove(DN, OBJECT_CLASSES);
	}

	@Test
	public void removeByDn_deleteFails_neverNotifiesAfterRemove() throws Exception {
		doThrow(new EntryNotFoundException("failed")).when(operationService).delete(anyString(), anyString());

		expectThrows(EntryDeleteException.class, () -> entryManager.removeByDn(DN, OBJECT_CLASSES));

		verify(operationService, never()).runAfterCommit(any());
		verify(subscriber, never()).onAfterRemove(any(), any());
	}

	@Test
	public void merge_whenNoRowIsUpdated_throwsWithEntryNotFoundCause() throws Exception {
		stubInternalAttributeNames();
		when(operationService.updateEntry(anyString(), eq("jansTest"), any())).thenReturn(false);

		EntryPersistenceException failure = expectThrows(EntryPersistenceException.class,
				() -> entryManager.merge(DN, OBJECT_CLASSES, replaceModification(), null));

		assertTrue(failure.getCause() instanceof EntryNotFoundException,
				"Cause was: " + failure.getCause());
	}

	@Test
	public void merge_whenConnectionFails_doesNotReportEntryNotFound() throws Exception {
		stubInternalAttributeNames();
		SQLException connectionFailure = new SQLException("", "08001");
		doThrow(new PersistenceException("update failed", connectionFailure)).when(operationService)
				.updateEntry(anyString(), eq("jansTest"), any());

		EntryPersistenceException failure = expectThrows(EntryPersistenceException.class,
				() -> entryManager.merge(DN, OBJECT_CLASSES, replaceModification(), null));

		assertFalse(failure.getCause() instanceof EntryNotFoundException, "Cause was: " + failure.getCause());
		assertNotNull(failure.getCause(), "The failure must keep its cause");
		assertEquals(failure.getCause().getCause(), connectionFailure);
	}

	private void stubInternalAttributeNames() {
		when(operationService.toInternalAttribute(anyString(), anyString()))
				.thenAnswer(invocation -> invocation.getArgument(1));
	}

	private static List<AttributeDataModification> replaceModification() {
		return List.of(new AttributeDataModification(AttributeModificationType.REPLACE,
				new AttributeData("jansName", "value")));
	}
}
