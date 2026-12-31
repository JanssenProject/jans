package io.jans.agama.timer;

import io.jans.agama.engine.misc.FlowUtils;
import io.jans.agama.engine.service.TrackingService;
import io.jans.agama.model.EngineConfig;
import io.jans.service.cdi.async.Asynchronous;
import io.jans.service.cdi.event.Scheduled;
import io.jans.service.timer.event.TimerEvent;
import io.jans.service.timer.schedule.TimerSchedule;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.util.concurrent.atomic.AtomicBoolean;
import java.time.*;

import org.slf4j.Logger;

@ApplicationScoped
public class MetricsAggregation {

    private static final int INTERVAL = 3600;    // one hour

    @Inject
    private Logger logger;
    
    @Inject
    private Event<TimerEvent> timerEvent;
    
    @Inject
    private FlowUtils futils;
    
    @Inject
    private EngineConfig engineConfig;
    
    @Inject
    private TrackingService tracker;
    
    private AtomicBoolean isActive;

    public void initTimer() {
        
        logger.info("Initializing Agama metrics aggregation Timer");        
        isActive = new AtomicBoolean(false);
        
        //Send event after the next hour starts
        OffsetTime now = OffsetTime.now(ZoneOffset.UTC);
        int delay = 3600 - 60 * now.getMinute() - now.getSecond();
        //A small random addition helps to avoid all pods doing daily metrics
        //consolidation at the same time
        timerEvent.fire(new TimerEvent(new TimerSchedule(delay + (int)(12 * Math.random()), INTERVAL),
                new MetricsAggregationEvent(), Scheduled.Literal.INSTANCE));
        
    }
    
    @Asynchronous
    public void run(@Observes @Scheduled MetricsAggregationEvent event) {

        if (!futils.serviceEnabled()) return;

        if (isActive.get()) return;
        
        if (!isActive.compareAndSet(false, true)) return;

        try {
            tracker.collect();
            logger.debug("Agama metrics aggregation timer has run.");
        } catch (Exception e) {
            logger.error("An error occurred while running aggregation timer", e);
        } finally {
            isActive.set(false);
        }

    }

}
