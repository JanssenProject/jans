package io.jans.as.common.model.stat;


import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.BinaryData;
import io.jans.orm.annotation.DN;
import io.jans.orm.annotation.DataEntry;
import io.jans.orm.annotation.JsonObject;
import io.jans.orm.annotation.ObjectClass;

import java.io.Serializable;

/**
 * @author Yuriy Zabrovarnyy
 */
@DataEntry
@ObjectClass(value = "jansStatEntry")
public class StatEntry implements Serializable {

    @DN
    private String dn;

    @AttributeName(name = "jansId")
    private String id;

    @AttributeName(name = "jansData")
    private String month;

    @BinaryData
    @AttributeName(name = "datBin")
    private byte[] userHllData;

    @BinaryData
    @AttributeName(name = "dat")
    private byte[] legacyUserHllData;

    @AttributeName(name = "attr")
    @JsonObject
    private Stat stat;

    public String getMonth() {
        return month;
    }

    public void setMonth(String month) {
        this.month = month;
    }

    public String getDn() {
        return dn;
    }

    public void setDn(String dn) {
        this.dn = dn;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public byte[] getUserHllData() {
        return userHllData;
    }

    public void setUserHllData(byte[] userHllData) {
        this.userHllData = userHllData;
    }

    public byte[] getLegacyUserHllData() {
        return legacyUserHllData;
    }

    public void setLegacyUserHllData(byte[] legacyUserHllData) {
        this.legacyUserHllData = legacyUserHllData;
    }

    public byte[] readUserHllData() {
        return legacyUserHllData != null ? legacyUserHllData : userHllData;
    }

    public void storeUserHllData(byte[] data, boolean sql) {
        setUserHllData(sql ? data : null);
        setLegacyUserHllData(sql ? null : data);
    }

    public Stat getStat() {
        if (stat == null)
            stat = new Stat();
        return stat;
    }

    public void setStat(Stat stat) {
        this.stat = stat;
    }
}
