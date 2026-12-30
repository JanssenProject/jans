package io.jans.agama.test.metrics;

import io.jans.agama.engine.service.*;
import io.jans.agama.model.*;
import io.jans.agama.model.metrics.*;
import io.jans.orm.PersistenceEntryManager;

import jakarta.annotation.PostConstruct;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

import org.mockito.*;
import org.mockito.testng.MockitoTestNGListener;
import org.testng.annotations.*;

import org.apache.logging.log4j.LogManager;
import org.slf4j.Logger;

import static org.testng.Assert.*;
import static org.mockito.Mockito.*;

@Listeners(MockitoTestNGListener.class)
public class MetricsTest {
    
    private static final int mxFrequentErrorsTracked = 5;
    private static final String collectMethodName = "collectAndReset";
    
    private org.apache.logging.log4j.Logger log = LogManager.getLogger(getClass());
    
    @Mock
    private Logger logger;

    @Mock
    private EngineConfig engineConfig;

    @Mock
    private FlowService fs;
    
	@Mock
	private PersistenceEntryManager em;
    
    @InjectMocks
    private TrackingService trackingService;
    
    private TrackingSettings tsets;
    
    @Test
    public void test() throws Exception {

        when(engineConfig.getTrackingSettings()).thenReturn(tsets);
        
        //Initialize trackingService
        Method[] methods = TrackingService.class.getDeclaredMethods();
        Method meme = Stream.of(methods)
                .filter(m -> m.isAnnotationPresent(PostConstruct.class)).findFirst().get();
        meme.setAccessible​(true);
        assertNull(meme.invoke(trackingService, new Object[0]));
        
        //Find the collector method
        meme = Stream.of(methods).filter(m -> m.getName().equals(collectMethodName))
                .findFirst().get();
        meme.setAccessible​(true);
        
        //Generate bulk of random calls
        //7 different flows, 9 runs per flow, between 10 and 15 instructions per run,
        //70% or more for accuracy of message errors collected
        ActivityGenerator ag = new ActivityGenerator(7, 9, 10, 15, mxFrequentErrorsTracked, 0.7, false);
        List<Callable<Void>> tasks = ag.generate(trackingService); 
        
        log.info("Executing tasks");
        //bombard trackingService
        Executors.newCachedThreadPool().invokeAll(intersperse(tasks,
                9 * 10  //runs multiplied by the min. number of instructions
        ));
        
        //Collect metrics
        Metrics meth = (Metrics) meme.invoke(trackingService, new Object[0]);
        assertTrue(ag.matches(meth));
        
        log.info("Collected metrics match data measured in tasks");

    }
    
    private static <T> List<T> intersperse(List<T> list, int offset) {
        
        //Generates a "more" close-to-natural sequence of events: in practice, flow requests from web
        //users arrive interspersed, not sequentially: flow A requests, then flow B requests, etc...
        int len = list.size(); 
        if (len <= offset) throw new IllegalArgumentException("List is too short");
        
        List<T> ll = new ArrayList<>(len);
        int chunks = len / offset;
        
        for (int k = 0; k < offset; k++) {
            for (int i = 0; i < chunks; i++) {
                ll.add(list.get(i * offset + k));                 
            }
        }
        //add the remainder if any
        ll.addAll(list.subList(chunks * offset, len));
        
        return ll;
        
    }
    
    @BeforeClass
    public void setUp() {
        tsets = new TrackingSettings();
        tsets.setMaxFrequentErrorsTracked(mxFrequentErrorsTracked);
    }
    
}
