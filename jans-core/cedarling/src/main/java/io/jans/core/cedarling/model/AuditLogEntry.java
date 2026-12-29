package io.jans.core.cedarling.model;

import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

import io.jans.net.InetAddressUtility;

/**
 * @version November 03, 2025
 */
public class AuditLogEntry {

    private final String ip;
    private final AuditActionType action;
    private final Date timestamp;
    private final String macAddress;
    private boolean isSuccess;
    private Map<String, Object> details;

    public AuditLogEntry(String ip, AuditActionType action) {
        this.ip = ip;
        this.action = action;
        this.timestamp = new Date();
        this.macAddress = InetAddressUtility.getMACAddressOrNull();
        this.isSuccess = false;
    }

    public String getIp() {
        return ip;
    }

    public AuditActionType getAction() {
        return action;
    }

    public Date getTimestamp() {
        return timestamp;
    }

    public String getMacAddress() {
        return macAddress;
    }

    public boolean isSuccess() {
        return isSuccess;
    }

    public void setSuccess(boolean success) {
        isSuccess = success;
    }

    /**
     * Adds a named detail of the audited call. A null value is ignored, and a repeated name replaces the
     * earlier value. The details are written under {@code details}, in insertion order, and the member is
     * left out when no detail is set, so entries that add none keep their existing JSON form.
     */
    public AuditLogEntry addDetail(String name, Object value) {
        if (name != null && value != null) {
            if (details == null) {
                details = new LinkedHashMap<>();
            }
            details.put(name, value);
        }
        return this;
    }

    /**
     * @return the details in insertion order, or {@code null} when none is set
     */
    public Map<String, Object> getDetails() {
        return details == null ? null : Collections.unmodifiableMap(details);
    }

}
