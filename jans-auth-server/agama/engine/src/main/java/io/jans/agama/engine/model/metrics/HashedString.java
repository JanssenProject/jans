package io.jans.agama.engine.model.metrics;

public class HashedString {
    
    private int id;    
    private String value;

    public HashedString(String str) {
        this(str, str.hashCode());    
    }
    
    public HashedString(String str, Integer hash) {
        
        if (str == null || hash == null)
            throw new IllegalArgumentException("Neither str nor hash can be null");
    
        setId(hash);
        setValue(str);

    }
    
    @Override
    public boolean equals(Object t) {

        try {
            return id == HashedString.class.cast(t).getId();
            //value.equals(hs.getValue()) is not done. Equality of ids is considered sufficient
        } catch (Exception e) {
            return false;
        }

    }
    
    @Override
    public int hashCode() {
        return id;
    }
    
    public int getId() {
        return id;
    }

    public void setId(int id) {
        this.id = id;
    }
    
    public String getValue() {
        return value;
    }
    
    public void setValue(String value) {
        this.value = value;
    }
    
}
