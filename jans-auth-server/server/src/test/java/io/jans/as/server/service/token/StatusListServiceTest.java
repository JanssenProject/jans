package io.jans.as.server.service.token;

import io.jans.as.model.common.FeatureFlagType;
import io.jans.as.model.config.WebKeysConfiguration;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.jwt.JwtClaims;
import io.jans.as.model.token.JsonWebResponse;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.service.DiscoveryService;
import io.jans.as.server.service.cluster.StatusIndexPoolService;
import io.jans.model.token.StatusIndexPool;
import io.jans.model.tokenstatus.StatusList;
import io.jans.model.tokenstatus.TokenStatus;
import jakarta.ws.rs.WebApplicationException;
import org.json.JSONObject;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import java.io.IOException;
import java.util.List;

import static org.mockito.Mockito.when;
import static org.testng.Assert.*;

@Listeners(MockitoTestNGListener.class)
public class StatusListServiceTest {

    @InjectMocks
    private StatusListService statusListService;

    @Mock
    private Logger log;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private ErrorResponseFactory errorResponseFactory;

    @Mock
    private DiscoveryService discoveryService;

    @Mock
    private StatusIndexPoolService statusTokenPoolService;

    @Mock
    private WebKeysConfiguration webKeysConfiguration;

    @Test(expectedExceptions = WebApplicationException.class)
    public void validateTime_whenTimeIsNotEmpty_shouldThrowException() {
        statusListService.validateTime("123");
    }

    @Test
    public void validateTime_whenTimeIsEmpty_shouldPass() {
        statusListService.validateTime(null);
    }

    @Test
    public void addStatusClaimWithIndex_whenFeatureFlagDisabled_shouldSkip() {
        when(errorResponseFactory.isFeatureFlagEnabled(FeatureFlagType.STATUS_LIST)).thenReturn(false);

        JwtClaims claims = new JwtClaims();
        ExecutionContext executionContext = new ExecutionContext();
        executionContext.setStatusListIndex(5);

        statusListService.addStatusClaimWithIndex(claims, executionContext);

        assertNull(claims.getClaim("status"));
    }

    @Test
    public void addStatusClaimWithIndex_whenIndexIsNull_shouldSkip() {
        when(errorResponseFactory.isFeatureFlagEnabled(FeatureFlagType.STATUS_LIST)).thenReturn(true);

        JwtClaims claims = new JwtClaims();
        ExecutionContext executionContext = new ExecutionContext();
        // index is null by default

        statusListService.addStatusClaimWithIndex(claims, executionContext);

        assertNull(claims.getClaim("status"));
    }

    @Test
    public void addStatusClaimWithIndex_whenIndexIsNegative_shouldSkip() {
        when(errorResponseFactory.isFeatureFlagEnabled(FeatureFlagType.STATUS_LIST)).thenReturn(true);

        JwtClaims claims = new JwtClaims();
        ExecutionContext executionContext = new ExecutionContext();
        executionContext.setStatusListIndex(-1);

        statusListService.addStatusClaimWithIndex(claims, executionContext);

        assertNull(claims.getClaim("status"));
    }

    @Test
    public void addStatusClaimWithIndex_whenValidIndex_shouldSetStatusClaim() {
        when(errorResponseFactory.isFeatureFlagEnabled(FeatureFlagType.STATUS_LIST)).thenReturn(true);
        when(discoveryService.getStatusListEndpoint()).thenReturn("https://example.com/status");

        JwtClaims claims = new JwtClaims();
        ExecutionContext executionContext = new ExecutionContext();
        executionContext.setStatusListIndex(42);

        statusListService.addStatusClaimWithIndex(claims, executionContext);

        JSONObject statusClaim = claims.getClaimAsJSON("status");
        assertNotNull(statusClaim);
        assertTrue(statusClaim.has("status_list"));
        JSONObject statusList = statusClaim.getJSONObject("status_list");
        assertEquals(statusList.getInt("idx"), 42);
        assertEquals(statusList.getString("uri"), "https://example.com/status");
    }

    @Test
    public void addStatusClaimWithIndex_viaJsonWebResponseDelegate_shouldSetStatusClaim() {
        when(errorResponseFactory.isFeatureFlagEnabled(FeatureFlagType.STATUS_LIST)).thenReturn(true);
        when(discoveryService.getStatusListEndpoint()).thenReturn("https://example.com/status");

        JsonWebResponse jwr = new JsonWebResponse();
        ExecutionContext executionContext = new ExecutionContext();
        executionContext.setStatusListIndex(10);

        statusListService.addStatusClaimWithIndex(jwr, executionContext);

        JSONObject statusClaim = jwr.getClaims().getClaimAsJSON("status");
        assertNotNull(statusClaim);
        JSONObject statusList = statusClaim.getJSONObject("status_list");
        assertEquals(statusList.getInt("idx"), 10);
        assertEquals(statusList.getString("uri"), "https://example.com/status");
    }

    @Test
    public void addStatusClaimWithIndex_whenIndexIsZero_shouldSetStatusClaim() {
        when(errorResponseFactory.isFeatureFlagEnabled(FeatureFlagType.STATUS_LIST)).thenReturn(true);
        when(discoveryService.getStatusListEndpoint()).thenReturn("https://example.com/status");

        JwtClaims claims = new JwtClaims();
        ExecutionContext executionContext = new ExecutionContext();
        executionContext.setStatusListIndex(0);

        statusListService.addStatusClaimWithIndex(claims, executionContext);

        JSONObject statusClaim = claims.getClaimAsJSON("status");
        assertNotNull(statusClaim);
        assertEquals(statusClaim.getJSONObject("status_list").getInt("idx"), 0);
    }

    @Test
    public void join_shouldCoverEveryAllocatedIndex() throws IOException {
        StatusIndexPool unused = pool(0, 0, 99, null);
        StatusList legacy = new StatusList(2);
        legacy.set(105, TokenStatus.INVALID.getValue());
        StatusIndexPool legacyPool = pool(1, 100, 199, legacy.getLst());
        StatusList revoked = new StatusList(2);
        revoked.set(205, TokenStatus.INVALID.getValue());
        StatusIndexPool used = pool(2, 200, 299, null);
        used.setBinaryData(revoked.encodeAsBytes());

        StatusList joined = StatusList.fromEncoded(
                StatusListService.join(List.of(unused, legacyPool, used), 2, log).getLst(), 2);

        assertEquals(joined.getSize(), 300);
        assertEquals(joined.get(5), TokenStatus.VALID.getValue());
        assertEquals(joined.get(105), TokenStatus.INVALID.getValue());
        assertEquals(joined.get(205), TokenStatus.INVALID.getValue());
        assertEquals(joined.get(299), TokenStatus.VALID.getValue());
    }

    @Test(expectedExceptions = IllegalStateException.class)
    public void join_whenPoolDataIsCorrupt_shouldFail() {
        StatusListService.join(List.of(pool(0, 0, 99, "not-a-status-list")), 2, log);
    }

    private static StatusIndexPool pool(int id, int startIndex, int endIndex, String data) {
        StatusIndexPool pool = new StatusIndexPool();
        pool.setId(id);
        pool.setStartIndex(startIndex);
        pool.setEndIndex(endIndex);
        pool.setData(data);
        return pool;
    }
}
