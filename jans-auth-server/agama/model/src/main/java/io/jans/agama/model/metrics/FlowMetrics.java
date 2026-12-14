//[line: (count, [errors... ]),...], crashed/timedout: (no, [errors...]), success: (no, run time), failed: (no, run time, [errors...]), [(template: count), ...]

package io.jans.agama.model.metrics;

import com.fasterxml.jackson.annotation.*;

import java.util.*;

/*
This is how an instance of this class looks like when serialized to json:

{
  "l": [ 0, 0, 10, 0, 20, ...],   <-- an int array of size 256
  
  "le": [ 1, 0, 3, 0, 2, ...],   <-- an int array of size 256
  
  "lc": {
    "0": { "1234": 1  },  <-- eg. for line of code 0, the hashes of the errors that occurred at that line and their frequencies
    "2:" { "1234": 1, "4567": 2 },  <-- the sum of all frequencies should match the value in "le", eg. in this case, le[2] is 3
    "4": { "4321": 1, "4567": 1 }, ...
  },
  
  "fc": { "2345": 1, "6789": 1 },   <-- hashes and frequencies of error (messages) associated to failed flows, ie. `Finish false` 
  
  "tv": { "0012": 1000, "9876": 5, "1122": 1 },   <-- hashes of paths of templates views and associated frequencies
  
  "c": 10, "t": 1, "s": 999, "f": 3,    <-- see bean's fields. These are sort of self-explanatory counters
  
  "sr": 5000, "fr": 3000  <-- these are average running times measured in milliseconds. See bean's fields
}

Actual strings (and their corresponding hashes) are found in bean Metrics.java 
*/

@JsonIgnoreProperties(ignoreUnknown = true)
public class FlowMetrics {
    
    public static final int MAX_LINE_NUMBER = Byte.MAX_VALUE - Byte.MIN_VALUE + 1;

    @JsonProperty("l")
    private int[] lineCounts = new int[MAX_LINE_NUMBER];
    
    @JsonProperty("le")
    private int[] lineErrorCounts = new int[MAX_LINE_NUMBER];

    @JsonProperty("lc")
    private HashMap<Integer, IntHMap> lineCommonErrors = new HashMap<>();
    
    @JsonProperty("fc")
    private IntHMap failedCommonErrors = new IntHMap();
    
    @JsonProperty("tv")
    private IntHMap templateViews = new IntHMap();
    
    @JsonProperty("c")
    private int crashed;

    @JsonProperty("t")
    private int timeout;
    
    @JsonProperty("s")
    private int successful;
    
    @JsonProperty("f")
    private int failed;
    
    @JsonProperty("sr")
    private int successAvgRuntime;
    
    @JsonProperty("fr")
    private int failedAvgRuntime;    
    
    public int[] getLineCounts() {
        return lineCounts;
    }
    
    public void setLineCounts(int[] lineCounts) {
        this.lineCounts = lineCounts;
    }

    public int[] getLineErrorCounts() {
        return lineErrorCounts;
    }
    
    public void setLineErrorCounts(int[] lineErrorCounts) {
        this.lineErrorCounts = lineErrorCounts;
    }

    public HashMap<Integer, IntHMap> getLineCommonErrors() {
        return lineCommonErrors;
    }
    
    public void setLineCommonErrors(HashMap<Integer, IntHMap> lineCommonErrors) {
        this.lineCommonErrors = lineCommonErrors;
    }

    public  IntHMap getFailedCommonErrors() {
        return failedCommonErrors;
    }
    
    public void setFailedCommonErrors(IntHMap failedCommonErrors) {
        this.failedCommonErrors = failedCommonErrors;
    }

    public  IntHMap getTemplateViews() {
        return templateViews;
    }
    
    public void setTemplateViews(IntHMap templateViews) {
        this.templateViews = templateViews;
    }
    
    public int getCrashed() {
        return crashed;
    }
    
    public void setCrashed(int crashed) {
        this.crashed = crashed;
    }

    public int getTimeout() {
        return timeout;
    }
    
    public void setTimeout(int timeout) {
        this.timeout = timeout;
    }

    public int getSuccessful() {
        return successful;
    }
    
    public void setSuccessful(int successful) {
        this.successful = successful;
    }

    public int getFailed() {
        return failed;
    }
    
    public void setFailed(int failed) {
        this.failed = failed;
    }

    public int getSuccessAvgRuntime() {
        return successAvgRuntime;
    }
    
    public void setSuccessAvgRuntime(int successAvgRuntime) {
        this.successAvgRuntime = successAvgRuntime;
    }

    public int getFailedAvgRuntime() {
        return failedAvgRuntime;
    }
    
    public void setFailedAvgRuntime(int failedAvgRuntime) {
        this.failedAvgRuntime = failedAvgRuntime;
    }
    
}
