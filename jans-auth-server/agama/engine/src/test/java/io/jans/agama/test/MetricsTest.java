package io.jans.agama.test;

import io.jans.agama.engine.service.TrackingService;

import org.mockito.*;
import org.mockito.testng.MockitoTestNGListener;
import org.testng.annotations.*;

@Listeners(MockitoTestNGListener.class)
public class MetricsTest {
 
    @InjectMocks
    TrackingService trackingService;
    
    @Test
    public void test() {
        //TODO: see #16187
    }
    
}
