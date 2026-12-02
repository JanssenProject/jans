package io.jans.agama.model.metrics;

import com.fasterxml.jackson.annotation.*;

import java.util.*;

/*
This is how an instance of this class looks like when serialized to json:

{
  "f": { "007": "co.acme.flow", "666": "io.jans.dummyAuth", ... },  <-- flow qualified names indexed by hash of name 
  "p": { "0012": "/dir/template.ftl", "9876": "/path/to/form.ftl" },  <-- paths to templates indexed by hash
  "e": { "1234": { "Number format exception: blah": 2 }, "4321": { "Fatal NPE": 1 } }, <-- relevant message errors and their frequencies indexed by hash of message
  "d": {
    "007": { ... }, <-- flow name hash coupled with the serialization of a FlowMetrics object
    "666": { ... }    
  }
}
*/

@JsonIgnoreProperties(ignoreUnknown = true)
public class Metrics {
    
    @JsonProperty("f")
    private ISHMap flowQnames = new ISHMap();
    
    @JsonProperty("p")
    private ISHMap paths = new ISHMap();
    
    @JsonProperty("e")
    private ISHMap errors = new ISHMap();
    
    @JsonProperty("d")
    private HashMap<Integer, FlowMetrics> data = new HashMap<>();
    
    public ISHMap getFlowQnames() {
        return flowQnames;    
    }
    
    public void setFlowQnames(ISHMap flowQnames) {
        this.flowQnames = flowQnames;    
    }
    
    public ISHMap getPaths() {
        return paths;    
    }
    
    public void setPaths(ISHMap paths) {
        this.paths = paths;    
    }
    
    public ISHMap getErrors() {
        return errors;
    }
    
    public void setErrors(ISHMap errors) {
        this.errors = errors;    
    }
    
    public HashMap<Integer, FlowMetrics> getData() {
        return data;
    }
    
    public void setData(HashMap<Integer, FlowMetrics> data) {
        this.data = data;    
    }
    
}
