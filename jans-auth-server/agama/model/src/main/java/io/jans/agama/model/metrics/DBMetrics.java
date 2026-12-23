package io.jans.agama.model.metrics;

import io.jans.orm.annotation.*;
import io.jans.orm.model.base.InumEntry;

@DataEntry
@ObjectClass(value = "agmMetrics")
public class DBMetrics extends InumEntry {
    
    @AttributeName(name = "jansRevision")
    private int day;
    
    @AttributeName(name = "jansActive")
    private boolean aggregated;
    
    @JsonObject
    @AttributeName(name = "document")
    private Metrics content;
    
    public int getDay() {
        return day;
    }

    public void setDay(int day) {
        this.day = day;
    }
    
    public boolean isAggregated() {
        return aggregated;
    }
    
    public void setAggregated(boolean aggregated) {
        this.aggregated = aggregated;
    }
    
    public Metrics getContent() {
        return content;
    }
    
    public void setContent(Metrics content) {
        this.content = content;
    }

}
