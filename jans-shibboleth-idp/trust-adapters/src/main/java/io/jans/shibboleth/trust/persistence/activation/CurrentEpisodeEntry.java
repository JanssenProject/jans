package io.jans.shibboleth.trust.persistence.activation;

import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.DataEntry;
import io.jans.orm.annotation.JsonObject;
import io.jans.orm.annotation.ObjectClass;
import io.jans.orm.model.base.BaseEntry;

import io.jans.shibboleth.trust.persistence.config.payload.ActivationDiagnosticsPayload;

/**
 * jans-orm storage entry for the current-episode pointer: at most one per trust relationship, keyed by the
 * trust-relationship id. Object class {@code jansTrustActivationEpisode}, under
 * {@code ou=trustActivationEpisodes,o=jans}; DN {@code inum=<trId>,ou=trustActivationEpisodes,o=jans}.
 * {@code jansWorkItemRef} names the current work item.
 *
 * <p>The pointer is a small state machine: an absent {@code jansEpisodeState} is a plain {@code CURRENT}
 * episode; {@code FINALIZING} and {@code CANCELLING} mark an accepted terminal decision that is not yet
 * settled. While resolving, {@code jansActivationDiag} durably holds the finalization intent so a crash
 * sweep can rebuild the in-flight {@code Finalization}.
 */
@DataEntry
@ObjectClass("jansTrustActivationEpisode")
public class CurrentEpisodeEntry extends BaseEntry {

    private static final long serialVersionUID = 1L;

    @AttributeName(name = "inum", ignoreDuringUpdate = true)
    private String inum;

    @AttributeName(name = "jansWorkItemRef")
    private String workItemRef;

    @AttributeName(name = "jansEpisodeState")
    private String state;

    @JsonObject
    @AttributeName(name = "jansActivationDiag")
    private ActivationDiagnosticsPayload diagnostics;

    public String getInum() {

        return inum;
    }

    public void setInum(String inum) {

        this.inum = inum;
    }

    public String getWorkItemRef() {

        return workItemRef;
    }

    public void setWorkItemRef(String workItemRef) {

        this.workItemRef = workItemRef;
    }

    public String getState() {

        return state;
    }

    public void setState(String state) {

        this.state = state;
    }

    public ActivationDiagnosticsPayload getDiagnostics() {

        return diagnostics;
    }

    public void setDiagnostics(ActivationDiagnosticsPayload diagnostics) {

        this.diagnostics = diagnostics;
    }
}
