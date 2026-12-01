package io.jans.agama.model.metrics;

import java.util.*;

public class MetricsUtil {
    
    public static Metrics consolidate(List<Metrics> metrics, int maxErrsTracked) {

        Metrics summary = new Metrics();
        HashMap<Integer, FlowMetrics> gata = new HashMap<>();

        ISHMap hqns = new ISHMap();
        ISHMap paths = new ISHMap();
        ISHMap errors = new ISHMap(32);
        ISHMap allErrors = new ISHMap(48);
        
        //Merge fqn, path, and error maps
        for (Metrics m: metrics) {
            hqns.putAll(m.getFlowQnames());
            paths.putAll(m.getPaths());
            allErrors.putAll(m.getErrors());
        }
        
        for (Integer hash: hqns.keySet()) {
        
            //accumulate the flow metrics of this flow
            List<FlowMetrics> fms = new ArrayList<>();
            for (Metrics m: metrics) {
                Optional.ofNullable(m.getData().get(hash)).ifPresent(fms::add);                               
            }
            
            int fmsLen = fms.size();
            
            if (fmsLen == 0) continue;
            
            if (fmsLen == 1) {
                gata.put(hash, fms.get(0));
                continue;
            }
            
            FlowMetrics acc = new FlowMetrics();            
            IntHMap tv = acc.getTemplateViews();
            IntHMap fce = acc.getFailedCommonErrors();
            HashMap<Integer, IntHMap> lce = acc.getLineCommonErrors();
            
            double sar = 0, far = 0;
            int s, f;
            
            for (FlowMetrics fm: fms) {
                sumInts(acc.getLineCounts(), fm.getLineCounts());
                sumInts(acc.getLineErrorCounts(), fm.getLineErrorCounts());
                
                s = fm.getSuccessful();
                f = fm.getFailed();
                
                acc.setCrashed(acc.getCrashed() + fm.getCrashed());
                acc.setTimeout(acc.getTimeout() + fm.getTimeout());
                acc.setSuccessful(acc.getSuccessful() + s);
                acc.setFailed(acc.getFailed() + f);

                sar += s * fm.getSuccessAvgRuntime();
                far += f * fm.getFailedAvgRuntime();
                
                accumulate(tv, fm.getTemplateViews());
                accumulate(fce, fm.getFailedCommonErrors());

                for (Integer ln: fm.getLineCommonErrors().keySet()) {
                
                    IntHMap ce = fm.getLineCommonErrors().get(ln);
                    IntHMap ceDest = lce.get(ln);
                    
                    if (ceDest == null) {
                        ceDest = new IntHMap();
                        lce.put(ln, ceDest);
                    }
                    accumulate(ceDest, ce);
                }
            }
            s = acc.getSuccessful();
            f = acc.getFailed();
            
            acc.setSuccessAvgRuntime(s < 1 ? 0 : Double.valueOf(sar / s).intValue());
            acc.setFailedAvgRuntime(f < 1 ? 0 : Double.valueOf(far / f).intValue());
            
            fce = computeFrequent(fce, maxErrsTracked);
            acc.setFailedCommonErrors(fce);
            fce.keySet().forEach(h -> errors.putIfAbsent(h, allErrors.get(h)));            

            for (Integer ln: lce.keySet()) {
                IntHMap m = computeFrequent(lce.get(ln), maxErrsTracked);
                lce.put(ln, m);
                m.keySet().forEach(h -> errors.putIfAbsent(h, allErrors.get(h)));
            }           
            
            gata.put(hash, acc);
        }
        
        summary.setData(gata);
        summary.setFlowQnames(hqns);
        summary.setPaths(paths);
        summary.setErrors(errors);
        return summary;
        
    }
    
    private static void sumInts(int[] initial, int[] toAdd) {
    
        for (int i = 0; i < initial.length; i++) {
            initial[i] += toAdd[i];
        }
        
    }

    private static void accumulate(IntHMap dest, IntHMap src) {

        for (Map.Entry<Integer, Integer> e: src.entrySet()) {
            
            int hash = e.getKey(); 
            Integer freq = Optional.ofNullable(dest.get(hash)).orElse(0);
            dest.put(hash, freq + e.getValue());
        }
        
    }
    
    private static IntHMap computeFrequent(IntHMap map, int cap) {

        //This is an approximate algorithm. Finding the first n largest
        //items in a collection requires sorting or sweeping the collection 
        //several times. In this case, the collection is just segmented in
        //n buckets of approximately the same size and the largest element 
        //of each bucket is picked. In the long run (after many calls with
        //fresh and old data), the elements that still remain can be said
        //to be representative (the "most" common/frequent)
        Set<Integer> keys = map.keySet();
        int sz = keys.size();
        
        if (sz <= cap) return map;
        
        IntHMap frequent = new IntHMap();
        int chunk = sz / cap;       //chunk is greater than zero
        int remainder = sz % cap;

        int elemsInChunk = 0;
        int extra = remainder > 0 ? 1 : 0;
        int max = Integer.MIN_VALUE, maxK = 0;
        
        for (Integer key: keys) {
            
            elemsInChunk++;
            int val = Optional.ofNullable(map.get(key)).orElse(0); 
            if (val > max) {
                max = val;
                maxK = key;
            }
                
            if (elemsInChunk == chunk + extra) {
                //bucket is full, report the largest found
                frequent.put(maxK, max);
                
                remainder--;
                elemsInChunk = 0;
                extra = remainder > 0 ? 1 : 0;
                max = Integer.MIN_VALUE;
            }
            
        }        
        return frequent;

    }

}
