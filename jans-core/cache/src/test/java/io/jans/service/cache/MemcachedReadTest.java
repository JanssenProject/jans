package io.jans.service.cache;

import net.spy.memcached.MemcachedClient;
import net.spy.memcached.OperationTimeoutException;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.testng.annotations.Test;

import static org.mockito.Mockito.when;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

public class MemcachedReadTest {
    @Mock
    private MemcachedClient client;
    @InjectMocks
    private MemcachedProvider provider;

    @Test
    public void verificationDistinguishesTimeoutFromMissingKey() throws Exception {
        try (AutoCloseable mocks = MockitoAnnotations.openMocks(this)) {
            when(client.gets("session")).thenThrow(new OperationTimeoutException("timeout")).thenReturn(null);
            expectThrows(OperationTimeoutException.class, () -> provider.isAbsent("session"));
            assertTrue(provider.isAbsent("session"));
        }
    }
}
