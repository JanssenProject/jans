---
tags:
  - administration
  - developer
  - script-catalog
---

# Client Registration scripts


The Jans-Auth server implements the OpenID Connect [Dynamic Client Registration](https://openid.net/specs/openid-connect-registration-1_0.html) specification. This allows developers to register a client with the Authorization Server (AS) without any intervention from the administrator. By default, all clients are given the same default scopes and attributes. Through the use of an interception script, this behavior can be modified. These scripts can be used to analyze the registration request and apply customizations to the registered client. For example, a client can be given specific scopes by analyzing the [Software Statement](https://www.rfc-editor.org/rfc/rfc7591.html#section-2.3) that is sent with the registration request.

## Behavior
By default, Janssen Server has no dynamic client registration scripts enabled, and all clients are given the same attributes. When a script is added and enabled, the script will run and return a `boolean` after applying logic to the registration request. If `true`, the client is registered and client credentials are returned. Generally, the script is global for all registration requests, and only one script is enabled at a time.

### Registration flow
```mermaid
sequenceDiagram
title Client Registration script
autonumber 1
RP->>Jans AS: /register request
Jans AS->>Jans AS: Is there a client registration script enabled?
Jans AS->>Jans AS: run script
note  right of Jans AS: Apply custom logic e.g <br/> Add scopes <br/> Set attributes <br/> validate SSA
Jans AS->>RP: return client credentials
```

## Interface
The client registration script implements the [ClientRegistrationType](https://github.com/JanssenProject/jans/blob/main/jans-core/script/src/main/java/io/jans/model/custom/script/type/client/ClientRegistrationType.java) interface. This extends methods from the base script type in addition to adding new methods:

### Inherited Methods
| Method header | Method description |
|:-----|:------|
| `def init(self, customScript, configurationAttributes)` | This method is only called once during the script initialization. It can be used for global script initialization, initiate objects etc. |
| `def destroy(self, configurationAttributes)` | This method is called once to destroy events. It can be used to free resource and objects created in the `init()` method |
| `def getApiVersion(self, configurationAttributes, customScript)` | The getApiVersion method allows API changes in order to do transparent migration from an old script to a new API. Only include the customScript variable if the value for getApiVersion is greater than 10 |

### New methods
| Method header | Method description |
|:-----|:------|
|`def createClient(self, context)`| Called when the dynamic client registration request is received. |
|`def updateClient(self, context)`|  Called when the PUT method is called on registration endpoint to update client details.  |
|`def getSoftwareStatementHmacSecret(self, context)`| Returns secret key which will be used to validate Software Statement if HMAC algorithm is used (e.g. HS256, HS512) |
|`def getSoftwareStatementJwks(self, context)`| Returns JWKS which will be used to validate Software Statement if keys are used (e.g. RS256) |
|`def modifyPutResponse(self, responseAsJsonObject, executionContext)`| Modifies the response from the PUT request to registration endpoint |
|`def modifyReadResponse(self, responseAsJsonObject, executionContext)`| Modifies the response from the GET request to registration endpoint |
|`def modifyPostResponse(self, responseAsJsonObject, executionContext)`| Modifies the response from the POST request to registration endpoint |

### Objects
| Object name | Object description |
|:-----|:------|
|`customScript`| The custom script object. [Reference](https://github.com/JanssenProject/jans/blob/main/jans-core/script/src/main/java/io/jans/model/custom/script/model/CustomScript.java) |
|`configurationAttributes`| `configurationProperties` passed in when adding custom script. `Map<String, SimpleCustomProperty> configurationAttributes` |
|`SimpleCustomProperty`| Map of configuration properties. [Reference](https://github.com/JanssenProject/jans/blob/main/jans-core/util/src/main/java/io/jans/model/SimpleCustomProperty.java) |
|`context`| [Reference](https://github.com/JanssenProject/jans/blob/main/jans-auth-server/server/src/main/java/io/jans/as/server/service/external/context/DynamicClientRegistrationContext.java) |
|`responseAsJsonObject`| Java JSONObject. [Reference](https://docs.oracle.com/javaee/7/api/javax/json/JsonObject.html) |
|`executionContext`| [Reference](https://github.com/JanssenProject/jans/blob/main/jans-auth-server/server/src/main/java/io/jans/as/server/model/common/ExecutionContext.java) |


## Common Use Case: Adding scopes defined in the script configuration parameters

### Script Type: Python

```python
--8<-- "script-catalog/client_registration/sample-script/SampleScript.py"
```

### Script Type: Java

```java
import io.jans.as.common.model.registration.Client;
import io.jans.as.persistence.model.Scope;
import io.jans.as.server.service.ScopeService;
import io.jans.as.server.service.external.context.DynamicClientRegistrationContext;
import io.jans.model.SimpleCustomProperty;
import io.jans.model.custom.script.model.CustomScript;
import io.jans.model.custom.script.type.client.ClientRegistrationType;
import io.jans.orm.util.ArrayHelper;
import io.jans.service.cdi.util.CdiUtil;
import org.json.JSONArray;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

public class ClientRegistration implements ClientRegistrationType {
    private static final Logger log = LoggerFactory.getLogger(ClientRegistration.class);

    JSONArray json_array = null;

    @Override
    public boolean init(Map<String, SimpleCustomProperty> configurationAttributes) {
        if (!configurationAttributes.containsKey("scope_list")) {
            log.info("Client registration. Initialization failed. Scope List not found.");
            return false;
        }
        String scope_list = configurationAttributes.get("scope_list").getValue2();
        json_array = new JSONArray(scope_list);
        return true;
    }

    @Override
    public boolean init(CustomScript customScript, Map<String, SimpleCustomProperty> configurationAttributes) {
        log.info("Client registration. Initialization.");
        log.info(configurationAttributes.toString());
        if (!configurationAttributes.containsKey("scope_list")) {
            log.info("Client registration. Initialization failed. Scope List not found.");
            return false;
        }
        String scope_list = configurationAttributes.get("scope_list").getValue2();
        json_array = new JSONArray(scope_list);
        return true;
    }

    @Override
    public boolean destroy(Map<String, SimpleCustomProperty> configurationAttributes) {
        log.info("Client registration. Destroy.");
        return true;
    }

    @Override
    public int getApiVersion() {
        return 11;
    }

    @Override
    public boolean createClient(Object context) {
        log.info("Client registration. CreateClient method");
        DynamicClientRegistrationContext regContext = (DynamicClientRegistrationContext) context;
        Client client = regContext.getClient();
        ScopeService scopeService = CdiUtil.bean(ScopeService.class);

        String[] currentScopes = client.getScopes();
        String[] newScopes = currentScopes.clone();

        for (int i = 0; i < json_array.length(); i++) {
            String scopeName = (String) json_array.get(i);
            Scope foundScope = scopeService.getScopeById(scopeName);
            if (foundScope == null) {
                log.info("Client registration. Scope not found");
                return false;
            }
            newScopes = ArrayHelper.addItemToStringArray(newScopes, foundScope.getDn());
        }

        client.setScopes(newScopes);
        log.info("Client registration. Scopes added.");

        return true;
    }

    @Override
    public boolean updateClient(Object context) {
        return true;
    }

    // This method needs to be overridden if client is providing an SSA with HMAC
    @Override
    public String getSoftwareStatementHmacSecret(Object context) {
        return "";
    }

    // This method needs to be overridden if client is providing an SSA and RS256 validation
    @Override
    public String getSoftwareStatementJwks(Object context) {
        return "";
    }

    @Override
    public String getDcrHmacSecret(Object o) {
        return "";
    }

    @Override
    public String getDcrJwks(Object o) {
        return "";
    }

    @Override
    public boolean isCertValidForClient(Object o, Object o1) {
        return false;
    }

    @Override
    public boolean modifyPutResponse(Object responseAsJsonObject, Object executionContext) {
        return true;
    }

    @Override
    public boolean modifyReadResponse(Object responseAsJsonObject, Object executionContext) {
        return true;
    }

    @Override
    public boolean modifyPostResponse(Object responseAsJsonObject, Object executionContext) {
        return true;
    }
}

```

## Use Case: Idempotent registration

A client that retries a registration request after a timeout can create duplicate clients. The sample script
[IdempotentRegistration.py](../../script-catalog/client_registration/idempotency/IdempotentRegistration.py) does not
create a second client for a repeated request. It returns the existing client instead.

The script reads the key from the `Idempotency-Key` header, or from the `idempotency_key` request parameter if the header is absent.

In `createClient` the script persists a marker entry (`jansCache` entity) with a DN derived from the SHA-256 hash of the key.
The persistence layer rejects a duplicate DN atomically, so the check is safe when several Jans nodes run in parallel.
No in-process lock is used.

The script needs SQL persistence for the `ou=cache` branch. Couchbase and Spanner insert by upsert, which overwrites
an existing marker, and LDAP does not report a duplicate DN as `DuplicateEntryException`. On other backends the script
logs an error and does not load.

| Marker state | Response to a request with the same key |
|:-----|:------|
| in progress, same request | `409 registration_in_progress` |
| completed, same request, client exists | `201` with the current representation of the existing client |
| completed, same request, client was deleted | marker is replaced and a new client is registered |
| any state, different request body or different `Authorization` header | `422 idempotency_key_reused` |

To return the existing client, `createClient` calls `context.createWebApplicationException(201, body)` and returns `false`.
The server then throws that `WebApplicationException` and sends its response. The body is built by `RegisterJsonService`,
so it contains the current client data, including `client_id`, `client_secret`, `registration_access_token` and `registration_client_uri`.
`modifyPostResponse` is not applied to this replayed response.

Each claim stores a random claim token in the marker and in the request. `modifyPostResponse` changes the marker to
`completed` after the client is persisted, but only if the marker still holds the token of this request. A marker that
another request claimed after expiry is not changed.

`modifyPostResponse` runs only for the default (highest level) enabled client registration script, so enable this
script as the default one.

Configuration properties:

| Property | Default | Description |
|:-----|:------|:------|
| `header_name` | `Idempotency-Key` | The request header that carries the key |
| `require_key` | `false` | If `true`, a request without a key gets `400 invalid_request` |
| `in_progress_ttl` | `120` | Seconds an in-progress marker blocks retries. It also bounds the block after a failed registration |
| `completed_ttl` | `86400` | Seconds a completed marker blocks duplicates |

Limits:

- A marker expires after its TTL. A request with the same key after expiry registers a new client.
- If persisting the client fails after the marker is claimed, retries get `409` until `in_progress_ttl` passes.
- If the server stops after the client is persisted but before the marker is completed, the client exists but the marker
  does not name it. Retries get `409` until `in_progress_ttl` passes and then register another client.
- An expired marker is read again just before it is replaced, but the read and the removal are separate calls. Two
  retries on different nodes can still both replace it in that short interval. Set `in_progress_ttl` well above the
  longest registration time.
- The replayed response contains the client secret and registration access token. Anyone who knows the idempotency key
  and sends the same request body and `Authorization` header gets them. The marker keeps a SHA-256 digest of the
  `Authorization` header, so with an initial access token only the same caller gets the replay. Use a random,
  unguessable key (for example a UUID v4), and serve the endpoint over TLS only.
- The replayed response shows the current client data. If the client was changed through the registration `PUT` after the first request, the changes appear in the replay.

A sample request is in [sample-request.sh](../../script-catalog/client_registration/idempotency/sample-request.sh).

### Sample Scripts

- [OpenBanking](../../script-catalog/client_registration/OpenBanking/client-registration.md)
