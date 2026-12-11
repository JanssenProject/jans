package io.jans.as.server.service.stat;

import io.jans.as.common.model.stat.StatEntry;
import io.jans.orm.PersistenceEntryManager;
import net.agkn.hll.HLL;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;

/**
 * @author Yuriy Zabrovarnyy
 */
@Listeners(MockitoTestNGListener.class)
public class StatResponseServiceTest {

    @InjectMocks
    private StatResponseService statResponseService;

    @Mock
    private PersistenceEntryManager entryManager;

    @Mock
    private StatService statService;

    @Mock
    private Logger log; // required, don't remove

    @Test
    public void buildResponse_whenCalled_shouldInvokeEntityManagerOneTimeBecauseSecondTimeResponseMustBeCached() {
        when(entryManager.findEntries(any(), any(), any())).thenReturn(new ArrayList<>());
        when(statService.getBaseDn()).thenReturn("");

        statResponseService.buildResponse(Collections.singleton("01"));
        statResponseService.buildResponse(Collections.singleton("01"));
        statResponseService.buildResponse(Collections.singleton("01"));

        // must be called exactly 1 time, all further calls should use cached response
        verify(entryManager, times(1)).findEntries(any(), any(), any());
    }

    @Test
    public void buildsReportFromLegacyAndBinaryHllEntries() {
        String month = "202612";
        HLL legacyHll = new HLL(15, 5);
        legacyHll.addRaw(1);
        StatEntry legacy = new StatEntry();
        legacy.setMonth(month);
        legacy.setLegacyUserHllData(legacyHll.toBytes());

        HLL binaryHll = new HLL(15, 5);
        binaryHll.addRaw(2);
        StatEntry binary = new StatEntry();
        binary.setMonth(month);
        binary.setUserHllData(binaryHll.toBytes());
        when(statService.getBaseDn()).thenReturn("ou=stat,o=jans");
        when(entryManager.findEntries(any(), any(), any())).thenReturn(new ArrayList<>(List.of(legacy, binary)));

        assertEquals(statResponseService.buildResponse(Collections.singleton(month))
                .getResponse().get(month).getMonthlyActiveUsers(), 2L);
    }
}
