package io.jans.orm.couchbase.impl.test;

import com.couchbase.client.core.error.CasMismatchException;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.GetResult;
import com.couchbase.client.java.kv.RemoveOptions;
import io.jans.orm.couchbase.operation.impl.CouchbaseConnectionProvider;
import io.jans.orm.couchbase.operation.impl.CouchbaseOperationServiceImpl;
import org.testng.annotations.Test;

import java.util.Properties;

import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

public class CouchbaseConditionalDeleteTest {
    @Test
    public void rechecksTheDocumentAfterAConflict() {
        CouchbaseConnectionProvider provider = mock(CouchbaseConnectionProvider.class, RETURNS_DEEP_STUBS);
        Collection collection = mock(Collection.class);
        when(provider.getBucketMappingByKey("key").getBucket().defaultCollection()).thenReturn(collection);
        GetResult first = mock(GetResult.class);
        when(first.cas()).thenReturn(123L);
        when(first.contentAsObject()).thenReturn(JsonObject.create().put("secret", "old"));
        GetResult changed = mock(GetResult.class);
        when(changed.contentAsObject()).thenReturn(JsonObject.create().put("secret", "new"));
        when(collection.get("key")).thenReturn(first, changed);
        when(collection.remove(eq("key"), any(RemoveOptions.class))).thenAnswer(call -> {
            RemoveOptions options = call.getArgument(1);
            assertEquals(options.build().cas(), 123L);
            throw mock(CasMismatchException.class);
        });
        CouchbaseOperationServiceImpl service = new CouchbaseOperationServiceImpl(new Properties(), provider);
        assertFalse(service.deleteIf("key", doc -> "old".equals(doc.getString("secret"))));
        verify(collection, times(2)).get("key");
        verify(collection).remove(eq("key"), any(RemoveOptions.class));
        verify(collection, never()).remove("key");
    }
}
