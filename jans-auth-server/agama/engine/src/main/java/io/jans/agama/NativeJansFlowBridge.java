package io.jans.agama;

import io.jans.agama.model.*;
import io.jans.agama.engine.model.FlowResult;
import io.jans.agama.engine.model.FlowStatus;
import io.jans.agama.engine.service.AgamaPersistenceService;
import io.jans.agama.engine.service.FlowService;
import io.jans.agama.engine.service.WebContext;
import io.jans.agama.engine.servlet.ExecutionServlet;
import io.jans.agama.engine.script.LogUtils;

import jakarta.inject.Inject;
import jakarta.enterprise.context.RequestScoped;
import java.io.IOException;

import org.slf4j.Logger;

@RequestScoped
public class NativeJansFlowBridge {
            
    @Inject
    private Logger logger;

    @Inject
    private EngineConfig engineConfig;
    
    @Inject
    private AgamaPersistenceService aps;
    
    @Inject
    private FlowService fs;
    
    @Inject
    private WebContext webContext;

    public String getTriggerUrl() {
        return webContext.getContextPath() + ExecutionServlet.URL_PREFIX + 
                "agama" + ExecutionServlet.URL_SUFFIX;       
    }
    
    public Boolean prepareFlow(String sessionId, String qname, String jsonInput, boolean nativeClient,
                String startUrl) throws Exception {
        
        logger.info("Preparing flow '{}'", qname);
        Boolean alreadyRunning = null;
        if (aps.flowEnabled(qname)) {

            FlowStatus st = aps.getFlowStatus(sessionId);
            alreadyRunning = st != null;
            
            if (alreadyRunning && !qname.equals(st.getQname())) {
                logger.warn("Flow {} seems to be already running. Will be terminated", st.getQname());
                fs.terminateFlow();
                st = null;
            }
            if (st == null) {

                int timeout = aps.getEffectiveFlowTimeout(qname, nativeClient);
                if (timeout <= 0) throw new Exception("Flow timeout negative or zero. " +
                        "Check your AS configuration or flow definition");                
                long expireAt = System.currentTimeMillis() + 1000L * timeout;                

                st = new FlowStatus();
                st.setStartedAt(FlowStatus.PREPARED);
                st.setQname(qname);
                st.setJsonInput(jsonInput);
                st.setFinishBefore(expireAt);
                st.setNativeClient(nativeClient);
                st.setStartUrl(startUrl);
                
                TrackingSettings tsets = engineConfig.getTrackingSettings();                
                if (tsets.isEnabled()) {
                    double factor = tsets.getSamplingFactor();

                    factor = Math.max(0.0, Math.min(factor, 1.0));
                    if (Math.random() < factor) {
                        //A non-null track hash implies this particular flow run is sampled
                        st.setTrackHash(qname.hashCode());
                    }
                }

                aps.createFlowRun(sessionId, st, expireAt);
                LogUtils.log("@w Effective timeout for this flow will be % seconds", timeout);
            }
        }        
        return alreadyRunning;

    }
    
    public FlowResult close() throws IOException {
        
        FlowStatus st = fs.getRunningFlowStatus();
        if (st == null) {
            logger.error("No current flow running");
            
        } else if (st.getStartedAt() != FlowStatus.FINISHED) {
            logger.error("Current flow hasn't finished");
            
        } else {
            fs.terminateFlow();
            return st.getResult();
        }
        return null;
        
    }
    
}
