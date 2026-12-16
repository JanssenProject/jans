package io.jans.agama.model.metrics;

import java.util.*;

public class ISHMap extends HashMap<Integer, String> {
    
    public ISHMap​(Map<Integer, String> map) {
        super(map);
    }
    
    public ISHMap(int capacity) {
        super(capacity);
    }

    public ISHMap() {
        super();
    }

}
