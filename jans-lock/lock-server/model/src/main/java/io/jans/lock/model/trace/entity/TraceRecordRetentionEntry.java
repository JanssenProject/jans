/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.trace.entity;

import java.io.Serializable;
import java.util.List;
import java.util.Objects;

import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.DataEntry;
import io.jans.orm.annotation.ObjectClass;
import io.jans.orm.annotation.Version;
import io.jans.orm.model.base.BaseEntry;

/**
 * Partial view of a {@code jansTraceRecord} row used only by evidence retention: the scan for due
 * rows and the update that turns a row into a tombstone. {@link TraceRecordEntry} marks every content
 * attribute {@code ignoreDuringUpdate}, so it cannot clear them; this class carries only the
 * attributes retention reads or changes. An update through this class reads and writes nothing else,
 * so every other column of the row is kept.
 *
 * <p>The content attributes ({@code jansTraceAssertion}, {@code jansTraceTokenKeys},
 * {@code jansTraceIdxKeys}, the policy columns) and the scan key {@code jansTraceRetentionKeyMs} are
 * cleared by setting them to {@code null}; {@code jansTraceRemovedAtMs} is set. {@code sortByName}
 * makes the scan order by the scan key inside the query, before the limit.
 *
 * @author Yuriy Movchan
 */
@DataEntry(sortByName = "jansTraceRetentionKeyMs")
@ObjectClass(value = "jansTraceRecord")
public class TraceRecordRetentionEntry extends BaseEntry implements Serializable {

    private static final long serialVersionUID = -2716455180734981520L;

    @AttributeName(name = "jansId", ignoreDuringUpdate = true)
    private String id;

    @AttributeName(name = "jansTraceDomainId", ignoreDuringUpdate = true)
    private String domainId;

    @AttributeName(name = "jansTraceRetentionKeyMs")
    private Long retentionKeyMs;

    @AttributeName(name = "jansTraceRemovedAtMs")
    private Long removedAtMs;

    @AttributeName(name = "jansTraceAssertion")
    private String assertion;

    @AttributeName(name = "jansTraceTokenKeys")
    private List<String> tokenKeys;

    @AttributeName(name = "jansTraceIdxKeys")
    private List<String> indexKeys;

    @AttributeName(name = "jansTracePolicyStoreId")
    private String policyStoreId;

    @AttributeName(name = "jansTracePolicyStoreVersion")
    private String policyStoreVersion;

    @AttributeName(name = "jansTraceBundleHash")
    private String bundleHash;

    @Version
    @AttributeName(name = "jansVersion", ignoreDuringUpdate = true)
    private Long version;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDomainId() {
        return domainId;
    }

    public void setDomainId(String domainId) {
        this.domainId = domainId;
    }

    public Long getRetentionKeyMs() {
        return retentionKeyMs;
    }

    public void setRetentionKeyMs(Long retentionKeyMs) {
        this.retentionKeyMs = retentionKeyMs;
    }

    public Long getRemovedAtMs() {
        return removedAtMs;
    }

    public void setRemovedAtMs(Long removedAtMs) {
        this.removedAtMs = removedAtMs;
    }

    public String getAssertion() {
        return assertion;
    }

    public void setAssertion(String assertion) {
        this.assertion = assertion;
    }

    public List<String> getTokenKeys() {
        return tokenKeys;
    }

    public void setTokenKeys(List<String> tokenKeys) {
        this.tokenKeys = tokenKeys;
    }

    public List<String> getIndexKeys() {
        return indexKeys;
    }

    public void setIndexKeys(List<String> indexKeys) {
        this.indexKeys = indexKeys;
    }

    public String getPolicyStoreId() {
        return policyStoreId;
    }

    public void setPolicyStoreId(String policyStoreId) {
        this.policyStoreId = policyStoreId;
    }

    public String getPolicyStoreVersion() {
        return policyStoreVersion;
    }

    public void setPolicyStoreVersion(String policyStoreVersion) {
        this.policyStoreVersion = policyStoreVersion;
    }

    public String getBundleHash() {
        return bundleHash;
    }

    public void setBundleHash(String bundleHash) {
        this.bundleHash = bundleHash;
    }

    public Long getVersion() {
        return version;
    }

    public void setVersion(Long version) {
        this.version = version;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        TraceRecordRetentionEntry that = (TraceRecordRetentionEntry) o;
        return Objects.equals(getDn(), that.getDn()) && Objects.equals(id, that.id)
                && Objects.equals(domainId, that.domainId) && Objects.equals(retentionKeyMs, that.retentionKeyMs)
                && Objects.equals(removedAtMs, that.removedAtMs) && Objects.equals(assertion, that.assertion)
                && Objects.equals(tokenKeys, that.tokenKeys) && Objects.equals(indexKeys, that.indexKeys)
                && Objects.equals(policyStoreId, that.policyStoreId)
                && Objects.equals(policyStoreVersion, that.policyStoreVersion)
                && Objects.equals(bundleHash, that.bundleHash) && Objects.equals(version, that.version);
    }

    @Override
    public int hashCode() {
        return Objects.hash(getDn(), id, domainId, retentionKeyMs, removedAtMs, assertion, tokenKeys, indexKeys,
                policyStoreId, policyStoreVersion, bundleHash, version);
    }

    @Override
    public String toString() {
        return "TraceRecordRetentionEntry [dn=" + getDn() + ", id=" + id + ", domainId=" + domainId
                + ", retentionKeyMs=" + retentionKeyMs + ", removedAtMs=" + removedAtMs + ", version=" + version
                + "]";
    }

}
