package io.jans.agama.engine.service;

import io.jans.agama.engine.exception.FlowTimeoutException;
import io.jans.agama.engine.model.metrics.*;
import io.jans.agama.model.metrics.*;
import io.jans.agama.model.*;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.search.filter.Filter;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.SecureRandom;
import java.time.ZonedDateTime;
import java.time.temporal.*;
import java.util.*;
import java.util.stream.Collectors;

import org.slf4j.Logger;

import static java.time.ZoneOffset.UTC;

@ApplicationScoped
public class TrackingService {

    //Do not edit this date
    private static final ZonedDateTime DAY_ZERO = ZonedDateTime.of(2026, 12, 15, 0, 0, 0, 0, UTC);
    
    private static final String BASE_DN = "ou=agmMetrics,o=jans";
    private static final String DN_TEMPLATE = "inum=%s," + BASE_DN;
    
    private SecureRandom rand = new SecureRandom();
    
    @Inject
    private Logger logger;

    @Inject
    private EngineConfig engineConfig;

    @Inject
    private FlowService fs;
    
	@Inject
	private PersistenceEntryManager em; 

    private volatile Collector collector;
    
    private Collector prevCollector;
    
    public void track(String fqn, Integer hash, int[] lines, Exception exception) {

        HashedString hfqn = mkHashedStringWT(fqn, hash);
        if (hfqn == null || lines == null) return;

        int len = lines.length;
        if (len == 0) return;

        boolean recordFreqs = !engineConfig.getTrackingSettings().isSkipInstructionFrequencies();

        if (recordFreqs)
            for (int i = 0; i < len - 1; i++)
                trackLine(hfqn, lines[i], null);
        
        if (exception != null || recordFreqs)
            trackLine(hfqn, lines[len - 1], exception);

    }
    
    // exception is not null here
    public void track(String fqn, Integer hash, Exception exception) {
        track(fqn, hash, new int[]{ 0 }, exception);
    }
    
    public void track(String fqn, Integer hash, int line, Exception exception) {
        track(fqn, hash, new int[]{ line }, exception);
    }

    public void reportFinished(String fqn, Integer hash, String error, long started) {

        try {
            HashedString hfqn = mkHashedStringWT(fqn, hash);
            if (hfqn == null) return;
            
            long elapsed = System.currentTimeMillis() - started;
            
            if (error == null) {
                collector.countFinished(hfqn, elapsed);
            } else {
                collector.countFailed(hfqn, error, elapsed);
            }
        } catch (Exception e) {
            logger.error("Error reporting finish of {}: {}", fqn, e.getMessage());
        }
        
    }
    
    public void reportTemplateView(String fqn, Integer hash, String path) {
        
        try {
            if (engineConfig.getTrackingSettings().isSkipTemplateViews()) return;

            HashedString hfqn = mkHashedStringWT(fqn, hash);
            if (hfqn == null) return;
    
            collector.countTemplateView(hfqn, path);
        } catch (Exception e) {
            logger.error("Error reporting template view {} of {}: {}", path, fqn, e.getMessage());
        }

    }
    
    private void trackLine(HashedString hfqn, int line, Exception exception) {

        try {
            boolean noExcep = exception == null;
            if (line == 0 && noExcep) return;
            //line number equal to zero means it is a report at the flow level in general;
            //it is expected to be accompanied with an error
            
            collector.countLine(hfqn, line, exception);
            if (!noExcep) {
                collector.countCrash(hfqn, FlowTimeoutException.class.isInstance(exception));
            }
        } catch (Exception e) {
            logger.error("Error tracking activity in line {} of {}: {}", line, hfqn.getValue(), e.getMessage());
        }

    }
    
    //Returns an instance of HashedString based on the params received only when tracking
    //is supposed to take place, otherwise returns null
    private HashedString mkHashedStringWT(String fqn, Integer hash) {

        try {
            if (fs.trackHash() == null ||
            //the list of excluded flows is very short in practice: sequential search of string is OK
                    engineConfig.getTrackingSettings().getExcludedFlows().contains(fqn))
                return null;
                
            return new HashedString(fqn, hash);
        } catch (Exception e) {
            //if something goes wrong, tracking is skipped
            return null;
        }

    }

    //Executed once an hour
    public void collect() {

        ZonedDateTime now = ZonedDateTime.now(UTC);
        int hour = now.getHour();
        int day = (int) ChronoUnit.DAYS.between(DAY_ZERO, now);

        //if it's between midnight and before 1:00, compute metrics of the previous day
        if (hour == 0 && day > 0) {
            Filter filter = Filter.createANDFilter(
		                Filter.createEqualityFilter("jansRevision", day - 1), 
		                Filter.createEqualityFilter("jansActive", false));
		    List<DBMetrics> entries = em.findEntries(BASE_DN, DBMetrics.class, filter);
		    int size = entries.size();
		    
		    if (size > 0) {		    
                //Consolidate hourly metrics into a single daily metrics object            
                List<Metrics> metrics = entries.stream().map(DBMetrics::getContent)
                        .collect(Collectors.toList());
                Metrics meth = MetricsUtil.consolidate(metrics,
                            engineConfig.getTrackingSettings().getMaxFrequentErrorsTracked());

                //Leave meth only, drop the rest
                logger.info("Persisting Agama daily metrics...");
                save(day - 1, true, meth);

                em.remove(BASE_DN, DBMetrics.class, filter, size);
		    }
        } else {
            //Add metrics for this hour
            Metrics meth = collectAndReset();

            if (!meth.getFlowQnames().isEmpty()) {
                //Save to DB (adds a new row to metrics table)
                logger.info("Persisting Agama collected metrics of the hour...");
                save(day, false, meth);
            }
        }
        //Note how data received between 23:00 and before midnight ends up stored (associated to)
        //the next day. I preferred not to do collection and consolidation in a single method call
        //here. I wanted to avoid this method doing too much computation.
        //This inaccuracy is acceptable. Data aggregation is not expected to be 100% perfect...
        //giving good estimates is fine

    }

    private Metrics collectAndReset() {
        
        prevCollector = collector;
        collector = mkCollector();
        return prevCollector.collect();

    }
    
    private Collector mkCollector() {        
        int mfet = engineConfig.getTrackingSettings().getMaxFrequentErrorsTracked();
        return new Collector(mfet, mfet);
    }

    private void save(int day, boolean isAgg, Metrics m) {

        String rndSuffix = Integer.toString(rand.nextInt(9000) + 1000);
        String inum = System.currentTimeMillis() + "-" + rndSuffix;
        
        DBMetrics memetrics = new DBMetrics();
        memetrics.setAggregated(isAgg);
        memetrics.setDay(day);
        memetrics.setInum(inum);
        memetrics.setDn(String.format(DN_TEMPLATE, inum));
        memetrics.setContent(m);

        em.persist(memetrics);

    }
    
    @PostConstruct
    private void init() {
        collector = mkCollector();
    }

}
