package io.jans.agama.engine.model.metrics;

import io.jans.agama.model.metrics.*;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.charset.StandardCharsets.UTF_8;

public class Collector {

    //Use short message errors so hashCode computation is fast   
    private static final int MAX_ERR_LEN = 128;

    private Set<HashedString> flows = ConcurrentHashMap.newKeySet(16);
    private Set<HashedString> templates = ConcurrentHashMap.newKeySet(16);
    private ConcurrentHashMap<HashedString, LongAdder> globalErrorsCounter = newMap(32);
    
    private ConcurrentHashMap<Triad, LongAdder> errorsCounter = newMap(256);
    private ConcurrentHashMap<Integer, LongAdder> crashCounter = newMap(16);
    private ConcurrentHashMap<Integer, LongAdder> timeoutCounter = newMap(6);

    private ConcurrentHashMap<Triad, LongAdder> templateViewCounter = newMap(6);
    
    private ConcurrentHashMap<Integer, LongAdder> finishedCounter = newMap(6);
    private ConcurrentHashMap<Integer, DoubleAdder> finishedTimeCounter = newMap(6);
    
    private ConcurrentHashMap<Triad, LongAdder> failedCounter = newMap(16);
    private ConcurrentHashMap<Integer, DoubleAdder> failedTimeCounter = newMap(6);
    
    private int maxErrorsTrackedPerLine, maxErrorsTrackedFailed;
    
    public Collector(int maxErrorsTrackedPerLine, int maxErrorsTrackedFailed) {
        this.maxErrorsTrackedPerLine = Math.max(1, maxErrorsTrackedPerLine);
        this.maxErrorsTrackedFailed = Math.max(1, maxErrorsTrackedFailed);
    }

    class Triad {
        
        int hfqn;
        int herror;
        byte line;

        boolean minLine;
        boolean noError;

        Triad(int hfqn, byte line, int herror) {

            minLine = line == Byte.MIN_VALUE;
            noError = herror == 0;
            
            this.hfqn = hfqn;
            this.herror = herror;
            this.line = line;
            
        }
        
        @Override
        public boolean equals(Object t) {

            try {
                Triad triad = Triad.class.cast(t);
                return line == triad.line && hfqn == triad.hfqn && herror == triad.herror;
            } catch (ClassCastException e) {
                return false;
            }                      
            
        }

        @Override
        public int hashCode() {

            int nbytes = Integer.BYTES + (noError ? 0 : Integer.BYTES) + (minLine ? 0 : 1);            
            ByteBuffer bb = ByteBuffer.allocate(nbytes).putInt(hfqn);
            
            if (!noError) {
                bb = bb.putInt(herror);
            }
            if (!minLine) {
                bb = bb.put(line);
            }
            return Arrays.hashCode(bb.array());
            
        }

    }

    //this is accessed by a single thread
    public Metrics collect() {

        HashMap<Integer, FlowMetrics> gata = new HashMap<>();
        ISHMap errors = new ISHMap();

        for (Map.Entry<Integer, LongAdder> e : crashCounter.entrySet()) {

            int hash = e.getKey();
            int sum = (int) e.getValue().sumThenReset();
            FlowMetrics meth = gata.get(hash);

            if (meth == null) {
                meth = new FlowMetrics();
                meth.setCrashed(sum);
                gata.put(hash, meth);
            } else {
                meth.setCrashed(meth.getCrashed() + sum);
            }
        }

        for (Map.Entry<Integer, LongAdder> e : timeoutCounter.entrySet()) {

            int hash = e.getKey();
            int sum = (int) e.getValue().sumThenReset();
            FlowMetrics meth = gata.get(hash);

            if (meth == null) {
                meth = new FlowMetrics();
                meth.setTimeout(sum);
                gata.put(hash, meth);
            } else {
                meth.setTimeout(meth.getTimeout() + sum);
            }
        }
 
        for (Map.Entry<Integer, LongAdder> e : finishedCounter.entrySet()) {

            int hash = e.getKey();
            int sum = (int) e.getValue().sum();
            FlowMetrics meth = gata.get(hash);

            if (meth == null) {
                meth = new FlowMetrics();
                meth.setSuccessful(sum);
                gata.put(hash, meth);
            } else {
                meth.setSuccessful(meth.getSuccessful() + sum);
            }
        }

        IntHMap failedFlowsCount = new IntHMap();
        for (Map.Entry<Triad, LongAdder> e : failedCounter.entrySet()) {

            Triad t = e.getKey();
            int hash = t.hfqn;
            int sum = (int) e.getValue().sumThenReset();

            failedFlowsCount.compute(hash, (k, v) -> v == null ? 0 : v + sum);            
            FlowMetrics meth = gata.get(hash);

            if (meth == null) {
                meth = new FlowMetrics();
                meth.setFailed(sum);
                gata.put(hash, meth);
            } else {
                meth.setFailed(meth.getFailed() + sum);
            }
            
            hash = t.herror;
            
            if (meth.getFailedCommonErrors().size() == maxErrorsTrackedFailed) {
                //map already contains enough info - no need to add more. Adjust
                //the frequency of this error instead
                Optional.ofNullable(globalErrorsCounter.get(new HashedString("-", hash)))
                        .ifPresent(la -> la.add(-sum));
            } else {
                int errFreq = Optional.ofNullable(
                        meth.getFailedCommonErrors().get(hash)).orElse(0);
                meth.getFailedCommonErrors().put(hash, errFreq + sum);
            }
        }
   
        for (Map.Entry<Integer, DoubleAdder> e : finishedTimeCounter.entrySet()) {

            int hash = e.getKey();
            double sum = e.getValue().sumThenReset();
            
            LongAdder adder = finishedCounter.get(hash);
            //this won't be null, in theory
            if (adder == null) continue;
            
            int avgRuntime = (int) (sum/adder.sumThenReset());
            
            FlowMetrics meth = gata.get(hash);
            //meth is not null because (see finishedCounter loop above)
            meth.setSuccessAvgRuntime(avgRuntime);            
        }

        for (Map.Entry<Integer, DoubleAdder> e : failedTimeCounter.entrySet()) {

            int hash = e.getKey();
            double sum = e.getValue().sumThenReset();
            
            Integer total = failedFlowsCount.get(hash);
            //this won't be null, in theory
            if (total == null) continue;

            FlowMetrics meth = gata.get(hash);
            //meth is not null because failedTimeCounter has the same keys of failedCounter
            meth.setFailedAvgRuntime((int)(sum / total));            
        }

        for (Map.Entry<Triad, LongAdder> e : templateViewCounter.entrySet()) {

            Triad t = e.getKey();       
            int hash = t.hfqn;
            
            int sum = (int) e.getValue().sumThenReset();
            FlowMetrics meth = gata.get(hash);

            if (meth == null) {
                meth = new FlowMetrics();
                gata.put(hash, meth);
            }
            
            IntHMap mayhem = meth.getTemplateViews();
        
            hash = t.herror;
            Integer errFreq = Optional.ofNullable(mayhem.get(hash)).orElse(0);
            mayhem.put(hash, errFreq + sum);
        }

        for (Map.Entry<Triad, LongAdder> e: errorsCounter.entrySet()) {
            
            Triad t = e.getKey();       
            int hash = t.hfqn;
            int lno = t.line - Byte.MIN_VALUE;  //shift the line number again
            int sum = (int) e.getValue().sumThenReset();
            
            FlowMetrics meth = gata.get(hash);
            if (meth == null) {
                meth = new FlowMetrics();
                gata.put(hash, meth);
            }
            
            if (t.noError) {
                meth.getLineCounts()[lno] += sum;
            } else {
                meth.getLineErrorCounts()[lno] += sum;
                
                hash = t.herror;
                IntHMap mayhem = meth.getLineCommonErrors().get(lno);

                if (mayhem == null) {
                    mayhem = new IntHMap();
                    meth.getLineCommonErrors().put(lno, mayhem);
                    
                } else if (mayhem.size() ==  maxErrorsTrackedPerLine) {
                    //map already contains enough info - no need to add more. Adjust
                    //the frequency of this error instead
                    Optional.ofNullable(globalErrorsCounter.get(new HashedString("-", hash)))
                            .ifPresent(la -> la.add(-sum));
                    continue;
                }

                Integer errFreq = Optional.ofNullable(mayhem.get(hash)).orElse(0);
                mayhem.put(hash, errFreq + sum);
            }                        
        }
        
        for (Map.Entry<HashedString, LongAdder> e: globalErrorsCounter.entrySet()) {     
            HashedString hs = e.getKey();
            int sum = (int) e.getValue().sumThenReset();
            
            if (sum > 0) {
                errors.put(hs.getId(), hs.getValue());
            }
        }

        Function<Set<HashedString>, ISHMap> f = set -> {
            return new ISHMap(set.stream().collect(
                        Collectors.toMap(HashedString::getId, HashedString::getValue)));
        };

        Metrics metrics = new Metrics();
        metrics.setData(gata);
        metrics.setErrors(errors);        
        metrics.setFlowQnames(f.apply(flows));        
        metrics.setPaths(f.apply(templates));
        
        return metrics;
        
    }

    public void countLine(HashedString fqn, int lno, Exception e) {

        if (lno < 0 || lno > FlowMetrics.MAX_LINE_NUMBER - 1) return;

        //make lno belong to interval [ Byte.MIN_VALUE, Byte.MAX_VALUE] 
        byte line = (byte) (lno + Byte.MIN_VALUE);

        String err = e == null ? "" : e.getMessage();
        //empty string means there was no error at all 
        if (err == null) {
            err = e.getClass().getName() + ": null";
        }

        int hError = countError(err);
        flows.add(fqn);
        increment(errorsCounter, new Triad(fqn.getId(), line, hError)); 
        
    }

    public void countCrash(HashedString fqn, boolean isTimeout) {
        flows.add(fqn);
        increment(isTimeout ? timeoutCounter : crashCounter, fqn.getId());
    }

    public void countTemplateView(HashedString fqn, String path) {
        
        flows.add(fqn);
        int hpath = path.hashCode();
        templates.add(new HashedString(path, hpath));
        
        //the "error" field in the triad is used to store the path hash.
        //Paths are not trimmed 
        increment(templateViewCounter, new Triad(fqn.getId(), (byte) 0, hpath));
    }

    public void countFinished(HashedString fqn, long elapsed) {
        flows.add(fqn);
        increment(finishedCounter, fqn.getId());
        accumulate(finishedTimeCounter, fqn.getId(), elapsed);
    }
    
    public void countFailed(HashedString fqn, String err, long elapsed) {
        
        flows.add(fqn);
        int hError = countError(err);
        increment(failedCounter, new Triad(fqn.getId(), (byte) 0, hError));        
        accumulate(failedTimeCounter, fqn.getId(), elapsed);

    }

    private int countError(String err) {

        if (err.length() == 0) return 0;
        
        String error = trim(err);
        int hError = error.hashCode();
        increment(globalErrorsCounter, new HashedString(error, hError));

        return hError;
        
    }

    private <K, V> ConcurrentHashMap<K,V> newMap(int initialCapacity) {
        return new ConcurrentHashMap<>(initialCapacity);
    }

    private static <K> void increment(ConcurrentHashMap<K, LongAdder> map, K key) {
        map.computeIfAbsent(key, k -> new LongAdder()).increment();
    }
    
    private static <K> void accumulate(ConcurrentHashMap<K, DoubleAdder> map, K key, long value) {
        map.computeIfAbsent(key, k -> new DoubleAdder()).add((double) value);
    }
    
    private static String trim(String str) {
        
        if (str.length() > MAX_ERR_LEN) return str.substring(0, MAX_ERR_LEN);
        return str;
        
    }

}
