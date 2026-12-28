# Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
#
# Idempotent dynamic client registration.
# Claims a marker entry (deterministic DN, persisted without prior lookup) before the client is persisted.
# The persistence layer rejects a duplicate DN atomically, so the claim is safe across cluster nodes.

from io.jans.model.custom.script.type.client import ClientRegistrationType
from io.jans.service.cdi.util import CdiUtil
from io.jans.as.model.config import StaticConfiguration
from io.jans.as.server.register.ws.rs import RegisterJsonService
from io.jans.as.server.service import ClientService
from io.jans.orm import PersistenceEntryManager
from io.jans.orm.exception import EntryPersistenceException
from io.jans.orm.exception.operation import DuplicateEntryException
from io.jans.orm.model.base import SimpleBranch
from io.jans.service.cache import NativePersistenceCacheEntity
from io.jans.util import StringHelper
from org.apache.commons.codec.digest import DigestUtils
from org.json import JSONObject, JSONArray
from java.lang import String as JString
from java.util import Date, Calendar, UUID

import java


class ClientRegistration(ClientRegistrationType):

    REQUEST_PARAM = "idempotency_key"
    DN_ATTRIBUTE = "jans.idempotency.dn"
    CLAIM_ATTRIBUTE = "jans.idempotency.claim"
    INSERT_ONLY_PERSISTENCE_TYPES = ["sql"]
    STATE_IN_PROGRESS = "in_progress"
    STATE_COMPLETED = "completed"

    def __init__(self, currentTimeMillis):
        self.currentTimeMillis = currentTimeMillis

    def init(self, customScript, configurationAttributes):
        print "Idempotent registration. Initialization"

        self.headerName = self.getConfig(configurationAttributes, "header_name", "Idempotency-Key")
        self.requireKey = self.getConfig(configurationAttributes, "require_key", "false").lower() == "true"
        self.inProgressTtl = int(self.getConfig(configurationAttributes, "in_progress_ttl", "120"))
        self.completedTtl = int(self.getConfig(configurationAttributes, "completed_ttl", "86400"))

        self.branchDn = "ou=cache," + self.getBaseDn()

        # tryClaim needs an insert that rejects an existing DN with DuplicateEntryException, which only SQL provides.
        persistenceType = CdiUtil.bean(PersistenceEntryManager).getPersistenceType(self.branchDn)
        if persistenceType not in self.INSERT_ONLY_PERSISTENCE_TYPES:
            print "Idempotent registration. Persistence type '%s' is not supported for markers. Supported: %s" % (persistenceType, ", ".join(self.INSERT_ONLY_PERSISTENCE_TYPES))
            return False

        self.ensureBranch()

        print "Idempotent registration. Initialized successfully"
        return True

    def destroy(self, configurationAttributes):
        return True

    def getApiVersion(self):
        return 11

    def createClient(self, context):
        httpRequest = context.getHttpRequest()
        if httpRequest is None:
            return True

        key = self.extractKey(context, httpRequest)
        if StringHelper.isEmpty(key):
            if self.requireKey:
                self.reject(context, 400, "invalid_request", "Idempotency key is required: header '%s' or request parameter '%s'" % (self.headerName, self.REQUEST_PARAM))
                return False
            return True

        dn = self.createDn(key)
        fingerprint = self.fingerprint(context.getRegisterRequest().getJsonObject())
        caller = self.callerDigest(httpRequest)
        claim = UUID.randomUUID().toString()

        entryManager = CdiUtil.bean(PersistenceEntryManager)
        entity = self.newEntity(dn, self.STATE_IN_PROGRESS, fingerprint, caller, claim, "", self.inProgressTtl)

        if self.tryClaim(entryManager, entity):
            self.rememberClaim(httpRequest, dn, claim)
            return True

        existing = entryManager.find(NativePersistenceCacheEntity, dn)
        if existing is not None and self.isExpired(existing):
            if self.replace(entryManager, existing, entity):
                self.rememberClaim(httpRequest, dn, claim)
                return True
            existing = entryManager.find(NativePersistenceCacheEntity, dn)

        if existing is None:
            self.reject(context, 409, "idempotency_conflict", "Concurrent registration with the same idempotency key. Retry later.")
            return False

        stored = self.readData(existing)
        if stored.optString("fingerprint") != fingerprint or stored.optString("caller") != caller:
            self.reject(context, 422, "idempotency_key_reused", "Idempotency key was already used with a different request.")
            return False

        if stored.optString("state") == self.STATE_IN_PROGRESS:
            self.reject(context, 409, "registration_in_progress", "Registration with this idempotency key is in progress.")
            return False

        client = CdiUtil.bean(ClientService).getClient(stored.optString("client_id"))
        if client is None:
            if self.replace(entryManager, existing, entity):
                self.rememberClaim(httpRequest, dn, claim)
                return True
            self.reject(context, 409, "idempotency_conflict", "Concurrent registration with the same idempotency key. Retry later.")
            return False

        response = CdiUtil.bean(RegisterJsonService).getJSONObject(client)
        context.createWebApplicationException(201, response.toString())
        return False

    def updateClient(self, context):
        return True

    def modifyPostResponse(self, responseAsJsonObject, executionContext):
        httpRequest = executionContext.getHttpRequest()
        client = executionContext.getClient()
        if httpRequest is None or client is None:
            return False

        dn = httpRequest.getAttribute(self.DN_ATTRIBUTE)
        claim = httpRequest.getAttribute(self.CLAIM_ATTRIBUTE)
        if dn is None or claim is None:
            return False

        try:
            entryManager = CdiUtil.bean(PersistenceEntryManager)
            entity = entryManager.find(NativePersistenceCacheEntity, dn)
            if entity is None:
                return False

            stored = self.readData(entity)
            if stored.optString("claim") != claim:
                print "Idempotent registration. Marker was claimed by another request, client %s is not recorded" % client.getClientId()
                return False

            stored.put("state", JString(self.STATE_COMPLETED))
            stored.put("client_id", JString(client.getClientId()))
            self.applyTtl(entity, self.completedTtl)
            self.writeData(entity, stored)
            entryManager.merge(entity)
        except java.lang.Exception, e:
            print "Idempotent registration. Failed to mark registration as completed: %s" % e
        return False

    def modifyPutResponse(self, responseAsJsonObject, executionContext):
        return False

    def modifyReadResponse(self, responseAsJsonObject, executionContext):
        return False

    def getSoftwareStatementHmacSecret(self, context):
        return ""

    def getSoftwareStatementJwks(self, context):
        return ""

    def getDcrHmacSecret(self, context):
        return ""

    def getDcrJwks(self, context):
        return ""

    def isCertValidForClient(self, cert, context):
        return False

    def getConfig(self, configurationAttributes, name, default):
        if configurationAttributes.containsKey(name):
            value = configurationAttributes.get(name).getValue2()
            if not StringHelper.isEmpty(value):
                return value
        return default

    def getBaseDn(self):
        clientsDn = CdiUtil.bean(StaticConfiguration).getBaseDn().getClients()
        return clientsDn[clientsDn.index(",") + 1:]

    def ensureBranch(self):
        entryManager = CdiUtil.bean(PersistenceEntryManager)
        if entryManager.hasBranchesSupport(self.branchDn) and not entryManager.contains(self.branchDn, SimpleBranch):
            branch = SimpleBranch()
            branch.setOrganizationalUnitName("cache")
            branch.setDn(self.branchDn)
            entryManager.persist(branch)

    def extractKey(self, context, httpRequest):
        key = httpRequest.getHeader(self.headerName)
        if StringHelper.isEmpty(key):
            requestJson = context.getRegisterRequest().getJsonObject()
            if requestJson is not None:
                key = requestJson.optString(self.REQUEST_PARAM, None)
        if StringHelper.isEmpty(key):
            return None
        return key.strip()

    def createDn(self, key):
        hashed = DigestUtils.sha256Hex("dcr-idempotency:" + key)
        return "uuid=%s,%s" % (hashed, self.branchDn)

    def newEntity(self, dn, state, fingerprint, caller, claim, clientId, ttl):
        data = JSONObject()
        data.put("state", JString(state))
        data.put("fingerprint", JString(fingerprint))
        data.put("caller", JString(caller))
        data.put("claim", JString(claim))
        data.put("client_id", JString(clientId))

        entity = NativePersistenceCacheEntity()
        entity.setDn(dn)
        entity.setId(dn[len("uuid="):dn.index(",")])
        entity.setCreationDate(Date())
        entity.setDeletable(True)
        self.writeData(entity, data)
        self.applyTtl(entity, ttl)
        return entity

    def readData(self, entity):
        return JSONObject(JString(entity.getData(), "UTF-8"))

    def writeData(self, entity, data):
        entity.setData(JString(data.toString()).getBytes("UTF-8"))

    def rememberClaim(self, httpRequest, dn, claim):
        httpRequest.setAttribute(self.DN_ATTRIBUTE, dn)
        httpRequest.setAttribute(self.CLAIM_ATTRIBUTE, claim)

    def callerDigest(self, httpRequest):
        authorization = httpRequest.getHeader("Authorization")
        if StringHelper.isEmpty(authorization):
            return ""
        return DigestUtils.sha256Hex(authorization)

    # Removes the observed marker and claims the DN. The marker is read again just before removal, so a marker that
    # another request claimed in the meantime is kept. Read and removal are separate calls, so two nodes can still
    # race in that short interval.
    def replace(self, entryManager, observed, entity):
        current = entryManager.find(NativePersistenceCacheEntity, observed.getDn())
        if current is not None:
            if self.readData(current).optString("claim") != self.readData(observed).optString("claim"):
                return False
            self.silentRemove(entryManager, observed.getDn())
        return self.tryClaim(entryManager, entity)

    def applyTtl(self, entity, ttl):
        calendar = Calendar.getInstance()
        calendar.add(Calendar.SECOND, ttl)
        entity.setTtl(ttl)
        entity.setExpirationDate(calendar.getTime())

    def tryClaim(self, entryManager, entity):
        try:
            entryManager.persist(entity)
            return True
        except EntryPersistenceException, e:
            if isinstance(e.getCause(), DuplicateEntryException):
                return False
            raise

    def isExpired(self, entity):
        expirationDate = entity.getExpirationDate()
        return expirationDate is not None and expirationDate.before(Date())

    def silentRemove(self, entryManager, dn):
        try:
            entryManager.remove(dn, NativePersistenceCacheEntity)
        except java.lang.Exception, e:
            print "Idempotent registration. Failed to remove expired marker: %s" % e

    def fingerprint(self, requestJson):
        if requestJson is None:
            return ""
        return DigestUtils.sha256Hex(self.canonical(requestJson, True))

    # JSON text with sorted keys: strings are quoted and escaped, so different requests give different text.
    def canonical(self, value, top):
        if isinstance(value, JSONObject):
            keys = sorted([k for k in value.keySet() if not (top and k == self.REQUEST_PARAM)])
            return "{" + ",".join(["%s:%s" % (JSONObject.quote(k), self.canonical(value.get(k), False)) for k in keys]) + "}"
        if isinstance(value, JSONArray):
            return "[" + ",".join([self.canonical(value.get(i), False) for i in range(value.length())]) + "]"
        if isinstance(value, basestring):
            return JSONObject.quote(value)
        if value is None or JSONObject.NULL.equals(value):
            return "null"
        return JSONObject.valueToString(value)

    def reject(self, context, status, error, description):
        body = JSONObject()
        body.put("error", JString(error))
        body.put("error_description", JString(description))
        context.createWebApplicationException(status, body.toString())
