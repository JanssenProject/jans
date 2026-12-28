package io.jans.orm.cloud.spanner.impl.test;

import com.google.cloud.spanner.*;
import io.jans.orm.cloud.spanner.model.TableMapping;
import io.jans.orm.cloud.spanner.operation.impl.SpannerConnectionProvider;
import io.jans.orm.cloud.spanner.operation.impl.SpannerOperationServiceImpl;
import org.testng.annotations.Test;

import java.util.Collections;
import java.util.Properties;

import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

public class SpannerConditionalDeleteTest {
    @Test
    public void readsAndDeletesInTheSameTransaction() {
        SpannerConnectionProvider provider = mock(SpannerConnectionProvider.class);
        DatabaseClient client = mock(DatabaseClient.class);
        TransactionRunner runner = mock(TransactionRunner.class);
        TransactionContext tx = mock(TransactionContext.class);
        when(provider.getClient()).thenReturn(client);
        when(client.readWriteTransaction()).thenReturn(runner);
        when(runner.run(any())).thenAnswer(call ->
                call.<TransactionRunner.TransactionCallable<Boolean>>getArgument(0).run(tx));
        TableMapping table = mock(TableMapping.class);
        when(provider.getTableMappingByKey("id", "session")).thenReturn(table);
        when(table.getTableName()).thenReturn("sessions");
        when(provider.getTableChildAttributes("sessions")).thenReturn(null);
        ResultSet rows = mock(ResultSet.class);
        when(tx.read(eq("sessions"), eq(KeySet.singleKey(Key.of("id"))), any())).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getType()).thenReturn(Type.struct(Collections.emptyList()));
        SpannerOperationServiceImpl service = new SpannerOperationServiceImpl(new Properties(), provider);
        assertFalse(service.deleteIf("id", "session", attrs -> false));
        verify(tx, never()).buffer(any(Mutation.class));
        assertTrue(service.deleteIf("id", "session", attrs -> true));
        verify(tx).buffer(Mutation.delete("sessions", Key.of("id")));
        verify(client, never()).singleUse();
    }
}
