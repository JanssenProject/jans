/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.as.common.model.session;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import io.jans.as.common.model.common.User;
import io.jans.orm.annotation.*;
import io.jans.orm.model.base.Deletable;

import jakarta.inject.Named;
import jakarta.persistence.Transient;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import java.io.Serializable;
import java.util.*;

import static io.jans.as.model.util.StringUtils.implode;
import static io.jans.as.model.util.StringUtils.spaceSeparatedToList;
import static org.apache.commons.lang3.BooleanUtils.isTrue;

/**
 * @author Yuriy Zabrovarnyy
 * @author Javier Rojas Blum
 * @version December 8, 2018
 */
@Named("sessionUser")
@DataEntry
@ObjectClass(value = "jansSessId")
public class SessionId implements Deletable, Serializable {

    public static final String OLD_SESSION_ID_ATTR_KEY = "old_session_id";
    public static final String OP_BROWSER_STATE = "opbs";

    private static final long serialVersionUID = -237476411915686378L;

    @DN
    private String dn;

    @AttributeName(name = "jansId")
    private String id;

    @AttributeName(name = "sid")
    private String outsideSid;

    @AttributeName(name = "jansLastAccessTime")
    private Date lastUsedAt;

    @AttributeName(name = "jansUsrDN")
    private String userDn;

    @AttributeName(name = "authnTime")
    private Date authenticationTime;

    @AttributeName(name = "jansState")
    private SessionIdState state;

    @AttributeName(name = "jansSessState")
    private String sessionState;

    @AttributeName(name = "jansPermissionGranted")
    private Boolean permissionGranted;

    @JsonObject
    @AttributeName(name = "jansPermissionGrantedMap")
    private SessionIdAccessMap permissionGrantedMap;

    @JsonObject
    @AttributeName(name = "jansSessAttr")
    private Map<String, String> sessionAttributes;

    @JsonObject
    @AttributeName(name = "jansAttrs")
    private SessionIdPredefinedAttributes predefinedAttributes;

    @AttributeName(name = "deviceSecret")
    private List<String> deviceSecrets;

    @AttributeName(name = "exp")
    private Date expirationDate;

    @AttributeName(name = "del")
    private Boolean deletable = true;

    @AttributeName(name = "creationDate")
    private Date creationDate = new Date();

    @JsonIgnore
    @Transient
    private transient boolean persisted;

    @JsonIgnore
    @Transient
    private transient volatile boolean replaced;

    @Transient
    private User user;

    @Expiration
    private int ttl;

    public SessionIdPredefinedAttributes getPredefinedAttributes() {
        if (predefinedAttributes == null) {
            return new SessionIdPredefinedAttributes();
        }
        return predefinedAttributes;
    }

    public SessionId setPredefinedAttributes(SessionIdPredefinedAttributes predefinedAttributes) {
        this.predefinedAttributes = predefinedAttributes;
        return this;
    }

    @NotNull
    public List<String> getDeviceSecrets() {
        if (deviceSecrets == null) deviceSecrets = new ArrayList<>();
        return deviceSecrets;
    }

    public void setDeviceSecrets(List<String> deviceSecrets) {
        this.deviceSecrets = deviceSecrets;
    }

    public int getTtl() {
        return ttl;
    }

    public void setTtl(int ttl) {
        this.ttl = ttl;
    }

    public String getDn() {
        return dn;
    }

    public void setDn(String dn) {
        this.dn = dn;
    }

    public SessionIdState getState() {
        return state;
    }

    public void setState(SessionIdState state) {
        this.state = state;
    }

    public String getSessionState() {
        return sessionState;
    }

    public void setSessionState(String sessionState) {
        this.sessionState = sessionState;
    }

    public String getOPBrowserState() {
        return sessionAttributes.get(OP_BROWSER_STATE);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public Date getLastUsedAt() {
        return lastUsedAt;
    }

    public void setLastUsedAt(Date lastUsedAt) {
        this.lastUsedAt = lastUsedAt;
    }

    public String getUserDn() {
        return userDn;
    }

    public void setUserDn(String userDn) {
        this.userDn = userDn != null ? userDn : "";
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public Date getAuthenticationTime() {
        return authenticationTime;
    }

    public void setAuthenticationTime(Date authenticationTime) {
        this.authenticationTime = authenticationTime;
    }

    public Boolean getPermissionGranted() {
        return permissionGranted;
    }

    public void setPermissionGranted(Boolean permissionGranted) {
        this.permissionGranted = permissionGranted;
    }

    public SessionIdAccessMap getPermissionGrantedMap() {
        if (permissionGrantedMap == null) {
            permissionGrantedMap = new SessionIdAccessMap();
        }
        return permissionGrantedMap;
    }

    public void setPermissionGrantedMap(SessionIdAccessMap permissionGrantedMap) {
        this.permissionGrantedMap = permissionGrantedMap;
    }

    public Boolean isPermissionGrantedForClient(String clientId) {
        return permissionGrantedMap != null && permissionGrantedMap.get(clientId);
    }

    public void addPermission(String clientId, Boolean granted) {
        addPermission(clientId, granted, null);
    }

    public void addPermission(String clientId, Boolean granted, Set<String> scopes) {
        if (permissionGrantedMap == null) {
            permissionGrantedMap = new SessionIdAccessMap();
        }
        maintainClientScopes(isTrue(granted), clientId, scopes);
        permissionGrantedMap.put(clientId, granted);
    }

    private void maintainClientScopes(boolean granted, String clientId, Set<String> scopes) {
        final String key = clientId + "_authz_scopes";
        if (!granted) {
            getSessionAttributes().remove(key);
            return;
        }

        if (scopes != null && !scopes.isEmpty()) {
            final String existingScopes = getSessionAttributes().get(key);

            final Set<String> resultScopes = Sets.newHashSet(scopes);
            resultScopes.addAll(spaceSeparatedToList(existingScopes));

            getSessionAttributes().put(key, implode(resultScopes, " "));
        }
    }


    @NotNull
    public Map<String, String> getSessionAttributes() {
        if (sessionAttributes == null) {
            sessionAttributes = Maps.newHashMap();
        }
        return sessionAttributes;
    }

    public void setSessionAttributes(Map<String, String> sessionAttributes) {
        this.sessionAttributes = sessionAttributes;
    }

    @JsonIgnore
    public boolean isPersisted() {
        return persisted;
    }

    @JsonIgnore
    public void setPersisted(boolean persisted) {
        this.persisted = persisted;
    }

    @JsonIgnore
    public boolean isReplaced() {
        return replaced;
    }

    public void markReplaced() {
        replaced = true;
    }

    public SessionId copyForRotation(String newId, String newDn) {
        SessionId copy = new SessionId();
        copy.id = newId;
        copy.dn = newDn;
        copy.outsideSid = getOutsideSid();
        copy.sessionState = sessionState;
        copy.permissionGranted = permissionGranted;
        if (permissionGrantedMap != null) {
            copy.permissionGrantedMap = new SessionIdAccessMap(new HashMap<>(permissionGrantedMap.getPermissionGranted()));
        }
        copy.sessionAttributes = new HashMap<>(getSessionAttributes());
        if (predefinedAttributes != null) {
            copy.predefinedAttributes = new SessionIdPredefinedAttributes().setIndex(predefinedAttributes.getIndex());
        }
        copy.deviceSecrets = deviceSecrets != null ? new ArrayList<>(deviceSecrets) : null;
        copy.deletable = deletable;
        copy.creationDate = new Date(creationDate.getTime());
        return copy;
    }

    public Date getExpirationDate() {
        return expirationDate;
    }

    public void setExpirationDate(Date expirationDate) {
        this.expirationDate = expirationDate;
    }

    public Boolean isDeletable() {
        return deletable != null ? deletable : true;
    }

    public void setDeletable(Boolean deletable) {
        this.deletable = deletable;
    }

    public Date getCreationDate() {
        return creationDate;
    }

    public void setCreationDate(Date creationDate) {
        this.creationDate = creationDate;
    }

    public void setOutsideSid(String outsideSid) {
        this.outsideSid = outsideSid;
    }

    public String getOutsideSid() {
        if (StringUtils.isBlank(outsideSid)) {
            outsideSid = UUID.randomUUID().toString();
        }
        return outsideSid;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        SessionId id1 = (SessionId) o;

        return !(id != null ? !id.equals(id1.id) : id1.id != null);
    }

    @Override
    public int hashCode() {
        return id != null ? id.hashCode() : 0;
    }

    @Override
    public String toString() {
        final StringBuilder sb = new StringBuilder();
        sb.append("SessionId {");
        sb.append("dn='").append(dn).append('\'');
        sb.append(", id='").append(id).append('\'');
        sb.append(", outsideSid='").append(outsideSid).append('\'');
        sb.append(", lastUsedAt=").append(lastUsedAt);
        sb.append(", userDn='").append(userDn).append('\'');
        sb.append(", authenticationTime=").append(authenticationTime);
        sb.append(", state=").append(state);
        sb.append(", expirationDate=").append(expirationDate);
        sb.append(", sessionState='").append(sessionState).append('\'');
        sb.append(", permissionGranted=").append(permissionGranted);
        sb.append(", permissionGrantedMap=").append(permissionGrantedMap);
        sb.append(", sessionAttributes=").append(sessionAttributes);
        sb.append(", persisted=").append(persisted);
        sb.append("}");
        return sb.toString();
    }
}
