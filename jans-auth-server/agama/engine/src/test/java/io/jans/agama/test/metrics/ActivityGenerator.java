package io.jans.agama.test.metrics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;

import io.jans.agama.model.metrics.*;
import io.jans.agama.engine.exception.FlowTimeoutException;
import io.jans.agama.engine.service.TrackingService;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

import org.apache.logging.log4j.*;

import static org.testng.Assert.*;

//All String constants should be kept below 128 chars
//See class io.jans.agama.engine.model.metrics.Collector

class Errors {
    
    static final String TIMEOUT = "You have exceeded the amount of " + 
                    "time required to complete your authentication";
                    
    static final String UNEXPECTED =  "Something went really wrong at the server";
    
    static final String[] MISC = new String[]{
        "Template not found",
        "Freemarker exception",
        "Cannot find property x of undefined",
        "x is not zero or a positive integer",
        "Foreign call failed. Exception: Spinning head NullPointerException"
    };

}

enum FinishAnomaly {

    FAILED_1("Your authn attempt did not work. Try again later"),
    FAILED_2("Too many attempts. Try again later"),
    MISSING("No Finish instruction was reached during execution of flow"),
    BAD_VALUE("Unexpected value received upon flow termination");
    
    String msg;
    
    FinishAnomaly(String msg) {
        this.msg = msg;
    }
    
}

enum Template {
    
    LOGIN("some/path/login.ftl"),
    CODE("path/otp/enter_code.ftl"),
    SCAN("path/scan_qr_code.th"),
    PASSKEY("path/passkey/prompt");
    
    String path;
    
    Template(String path) {
        this.path = path;
    } 
    
}

public class ActivityGenerator {
    
    private Logger log = LogManager.getLogger(getClass());

    private static final double FIFTH_PR = 0.2;
    private static final double RENDER_PR = 0.4;
    private static final double REPEAT_LN_PR = 0.3;
    private static final double HALF_PR = 0.5;
    
    private int nflows;
    private int replays;
    private int minEventsPerFlow;
    private int maxEventsPerFlow;
    private int maxCommonErrors;
    
    private boolean logFlowMetrics;
    private ObjectMapper mapper;
    private Metrics metrix;
    private Random randy;
    
    public ActivityGenerator(int nflows, int replays, int minEventsPerFlow, int maxEventsPerFlow,
            int maxCommonErrors, long seed, boolean logFlowMetrics) {

        this.nflows = nflows;
        this.replays = replays;
        this.minEventsPerFlow = minEventsPerFlow;
        this.maxEventsPerFlow = maxEventsPerFlow;
        this.maxCommonErrors = maxCommonErrors;
        this.logFlowMetrics = logFlowMetrics;
        
        mapper = new ObjectMapper();
        metrix = new Metrics();
        randy = new Random(seed);
        log.info("Random seed is {}", seed);

    }
    
    public List<Callable<Void>> generate(TrackingService ts) {
        
        List<Callable<Void>> list = new ArrayList<>();       
        for (int i = 0; i < nflows; i++) {
            
            String flowName = "" + rand();
            int hash = flowName.hashCode();                
            FlowMetrics fm = new FlowMetrics();
            
            for (int j = 0; j < replays; j++) {

                int line = 1;
                int events = minEventsPerFlow +
                    (int)(rand() * (1 + maxEventsPerFlow - minEventsPerFlow));
                
                for (int k = 1; k <= events; k++) {
                    list.add(makeTask(flowName, hash, line, k == events, ts, fm));
                    if (rand() > REPEAT_LN_PR) line++;
                    //line is not always incremented: it gives the chance to simulate
                    //repetition of an instruction, ie. loops
                }
            }
            metrix.getData().put(hash, fm);
        }
        log.info("{} asynchronous tasks generated for {} flows", list.size(), nflows);
        return list;

    }
    
    //Determines if the metrics passed match the metrics computed by the task generation
    public void verifyMatch(Metrics m) {
        
        Map<Integer, FlowMetrics> dataEx = metrix.getData();
        Set<Integer> flows = dataEx.keySet();

        Map<Integer, FlowMetrics> data = m.getData();
        assertTrue(flows.equals(data.keySet()), "Flow sets do not match");
            
        flows.forEach(fl -> verifyApproximateMatch(data.get(fl), dataEx.get(fl)));

    }
    
    private void verifyApproximateMatch(FlowMetrics metrics, FlowMetrics expected) {
        
        if (logFlowMetrics) {
            try {
                log.info("Metrics from TrackingService:\n{}", mapper.writeValueAsString(metrics));
                log.info("Expected:\n{}", mapper.writeValueAsString(expected));
            } catch (JsonProcessingException e) {
                fail(e.getMessage());
            }
        }
        
        //Compares scalar measures and arrays using strict equality, then "common errors"
        //in an approximate manner. Average runtimes are not accounted in this test
        assertEquals(metrics.getCrashed(), expected.getCrashed(), "Property mismatch: crashed");
        assertEquals(metrics.getTimeout(), expected.getTimeout(), "Property mismatch: timeout");
        assertEquals(metrics.getSuccessful(), expected.getSuccessful(), "Property mismatch: successful");
        assertEquals(metrics.getFailed(), expected.getFailed(), "Property mismatch: failed");
        
        assertEquals(metrics.getLineCounts(), expected.getLineCounts(), "Array mismatch: lineCounts");            
        assertEquals(metrics.getLineErrorCounts(), expected.getLineErrorCounts(), "Array mismatch: lineErrorCounts");
        
        assertEquals(metrics.getTemplateViews(), expected.getTemplateViews(), "Map mismatch: templateViews");
        verifyApproximateMatch(metrics.getFailedCommonErrors(), expected.getFailedCommonErrors(), maxCommonErrors, true);
        
        Map<Integer, IntHMap> lce = metrics.getLineCommonErrors();
        Map<Integer, IntHMap> exLce = expected.getLineCommonErrors();
            
        assertEquals(lce.size(), exLce.size(), "Map size mismatch: lineCommonErrors");
        
        exLce.keySet().forEach(ln -> verifyApproximateMatch(lce.get(ln), exLce.get(ln), maxCommonErrors, false));

    }
    
    private void verifyApproximateMatch(IntHMap histogram, IntHMap expected, int maxLen,
            boolean acceptEmpty) {

        assertNotNull(histogram, "Null histogram");
        
        int size = histogram.size();
        assertFalse(!acceptEmpty && (size == 0 || expected.isEmpty()), "Unexpected empty map");
        assertFalse(size > maxLen, "Histogram has more than " + maxLen + " elements");       

        Set<Integer> keys = new HashSet<>(histogram.keySet());        
        Set<Integer> expKeys = new HashSet<>(expected.keySet());
        //keys should be a subset of expKeys, and the associated frequencies in
        //histogram should be no higher than those found in expected
        
        for (Integer el: keys) {
            Integer exFreq = expected.get(el); 
            assertNotNull(exFreq, "Element " + el + " not found in expected map");
            assertFalse(histogram.get(el) > exFreq, "Frequency of element " + el + " higher than expected");            
        }

    }
    
    public Callable<Void> makeTask(String fqn, int hash, int line, boolean last,
                TrackingService ts, FlowMetrics fm) {

        String templatePath = null;
        int lno = line;
        boolean finish = false;
        String finishError = null;        
        Exception ex = null;
        
        if (last) {
            finish = rand() > FIFTH_PR;

            if (finish) {
                if (rand() < FIFTH_PR) {
                    finishError = rand() < HALF_PR ?
                            FinishAnomaly.FAILED_1.msg : FinishAnomaly.FAILED_2.msg;                        
                }
            } else {
                String msg = rand() < HALF_PR ?
                        FinishAnomaly.MISSING.msg : FinishAnomaly.BAD_VALUE.msg;
                ex = new Exception(msg);
            }
        }

        if (!finish && ex == null) {
            
            if (rand() < FIFTH_PR) {
                //this is a crash!                
                String msg = null;
                
                if (rand() < FIFTH_PR) {
                    //report error at flow level
                    lno = 0;
                    
                    if (rand() < HALF_PR) {
                        //Let it be a timeout
                        ex = new FlowTimeoutException(Errors.TIMEOUT, fqn);
                    } else {
                        msg = Errors.UNEXPECTED;
                    }
                } else {
                    //pick an error randomly
                    msg = Errors.MISC[(int)(rand() * Errors.MISC.length)]; 
                }
                
                if (msg != null) {
                    ex = new Exception(msg);
                }
                
            } else if (rand() < RENDER_PR) {
                Template[] templates = Template.values();
                
                //pick a random template
                templatePath = templates[(int)(rand() * templates.length)].path;
            }
        }
        
        fillFlowMetrics(fm, lno, finish, finishError, ex, templatePath);
        
        //Variables in the lambda expression must be "Final"
        String templatePathF = templatePath;
        int lnoF = lno;
        boolean finishF = finish;
        String finishErrorF = finishError;        
        Exception exF = ex;
        
        return () -> {
            //track intruction execution
            ts.track(fqn, hash, lnoF, exF);
            
            if (exF == null) {
                if (templatePathF != null) {
                    //Successful page render
                    ts.reportTemplateView(fqn, hash, templatePathF);
                } else if (finishF) {
                    ts.reportFinished(fqn, hash, finishErrorF,
                            System.currentTimeMillis() - 5000);
                }
            }
            return null;
        };
        
    }
    
    private void fillFlowMetrics(FlowMetrics fm, int lno, boolean finish, String finishError,
            Exception ex, String templatePath) {
        
        if (ex == null) {
            //Instruction executed normally
            fm.getLineCounts()[lno]++;
            
            if (templatePath != null) {
                addOne(fm.getTemplateViews(), templatePath);
            }

            if (finish) {                
                if (finishError == null) {                
                    fm.setSuccessful(fm.getSuccessful() + 1);
                } else {
                    fm.setFailed(fm.getFailed() + 1);
                    addOne(fm.getFailedCommonErrors(), finishError);
                }
            }
        } else {
            //This was either a crash or a timeout
            fm.getLineErrorCounts()[lno]++;
            
            if (FlowTimeoutException.class.isInstance(ex)) {
                fm.setTimeout(fm.getTimeout() + 1);
            } else {
                fm.setCrashed(fm.getCrashed() + 1);
            }
            
            IntHMap lce = fm.getLineCommonErrors().get(lno);
            if (lce == null) {
                lce = new IntHMap();
                fm.getLineCommonErrors().put(lno, lce);
            }
            addOne(lce, ex.getMessage());
        }
        
    }

    private double rand() {
        return randy.nextDouble();
    }
    
    private static void addOne(IntHMap map, String str) {        
        map.merge(str.hashCode(), 1, Math::addExact);
    }
    
}
