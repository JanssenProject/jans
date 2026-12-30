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
    private double acceptableRatio;
    
    private boolean logFlowMetrics;
    private ObjectMapper mapper;
    private Metrics metrix;
    
    public ActivityGenerator(int nflows, int replays, int minEventsPerFlow,
            int maxEventsPerFlow, int maxCommonErrors, double acceptableRatio,
            boolean logFlowMetrics) {

        this.nflows = nflows;
        this.replays = replays;
        this.minEventsPerFlow = minEventsPerFlow;
        this.maxEventsPerFlow = maxEventsPerFlow;
        this.maxCommonErrors = maxCommonErrors;
        this.acceptableRatio = acceptableRatio;
        this.logFlowMetrics = logFlowMetrics;
        
        mapper = new ObjectMapper();
        metrix = new Metrics();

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
    public boolean matches(Metrics m) {
        
        Map<Integer, FlowMetrics> dataEx = metrix.getData();
        Set<Integer> flows = dataEx.keySet();

        Map<Integer, FlowMetrics> data = m.getData();
        if (!flows.equals(data.keySet())) return false;
            
        for (Integer fl: flows) {            
            if (!approximateMatch(data.get(fl), dataEx.get(fl))) return false;
        }
        return true;

    }
    
    private boolean approximateMatch(FlowMetrics metrics, FlowMetrics expected) {
        
        if (logFlowMetrics) {
            try {
                log.info("Metrics from TrackingService:\n{}", mapper.writeValueAsString(metrics));
                log.info("Expected:\n{}", mapper.writeValueAsString(expected));
            } catch (JsonProcessingException e) {
                log.error(e.getMessage());
                return false;
            }
        }
        
        //Compares scalar measures and arrays using strict equality, and "common errors"
        //in an approximate manner. Average runtimes are not accounted in this test
        if (metrics.getCrashed() == expected.getCrashed() && metrics.getTimeout() == expected.getTimeout() &&
            
            metrics.getSuccessful() == expected.getSuccessful() && metrics.getFailed() == expected.getFailed() &&
        
            metrics.getTemplateViews().equals(expected.getTemplateViews()) &&
            
            Arrays.equals(metrics.getLineCounts(), expected.getLineCounts()) &&        
            
            Arrays.equals(metrics.getLineErrorCounts(), expected.getLineErrorCounts())) {
        
            Map<Integer, IntHMap> lce = metrics.getLineCommonErrors();
            Map<Integer, IntHMap> exLce = expected.getLineCommonErrors();
            
            if (lce.size() == exLce.size() && approximateMatch(metrics.getFailedCommonErrors(),
                    expected.getFailedCommonErrors(), maxCommonErrors)) {
            
                for (Integer ln: exLce.keySet()) {
                    if (!approximateMatch(lce.get(ln), exLce.get(ln), maxCommonErrors))
                        return false;
                }
                return true;
            }    
        }            
        return false;

    }
    
    private boolean approximateMatch(IntHMap histogram, IntHMap expected, int maxLen) {

        if (histogram == null) return false;
        
        if (histogram.isEmpty() && expected.isEmpty()) return true;

        List<Map.Entry<Integer, Integer>> ele = new ArrayList<>(expected.entrySet());
        //Sort by frequency descending
        ele.sort((e1, e2) -> Integer.compare(e2.getValue(), e1.getValue()));
        //Select the keys associated with the higher frequencies
        Set<Integer> expectedKeys = ele.subList(0, Math.min(ele.size(), maxLen)).stream()
                .map(Map.Entry::getKey).collect(Collectors.toSet());
        
        Set<Integer> keys = new HashSet<>(histogram.keySet());
        int size = keys.size();
        keys.removeAll(expectedKeys);

        //At least minMatches should have been removed from the set
        int minMatches = (int)(acceptableRatio * expectedKeys.size());        
        return size - keys.size() >= minMatches;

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
    
    private static double rand() {
        return Math.random();
    }
    
    private static void addOne(IntHMap map, String str) {        
        map.merge(str.hashCode(), 1, Math::addExact);
    }
    
}
