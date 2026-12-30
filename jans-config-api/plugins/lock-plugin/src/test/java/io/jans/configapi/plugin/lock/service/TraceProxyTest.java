package io.jans.configapi.plugin.lock.service;

import static org.testng.Assert.*;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.apache.http.HttpResponse;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.BasicHttpEntity;
import org.apache.http.message.BasicHttpResponse;
import org.testng.annotations.Test;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.configapi.core.service.ConfigHttpService;
import io.jans.configapi.plugin.lock.rest.TraceResource;
import io.jans.configapi.service.auth.ConfigurationService;
import io.jans.model.net.HttpServiceResponse;
import jakarta.ws.rs.core.Response;

public class TraceProxyTest {

    @Test
    public void preservesResponsesAndCredentials() {
        for (int status : new int[] { 200, 400, 401, 403, 404, 409, 500 }) {
            byte[] body = "{\"response\":{\"records\":[]},\"next_cursor\":\"opaque\"}".getBytes(StandardCharsets.UTF_8);
            BasicHttpResponse upstream = new BasicHttpResponse(HttpVersion.HTTP_1_1, status, "Lock");
            upstream.setEntity(new ByteArrayEntity(body));
            upstream.addHeader("Content-Type", "application/json");
            upstream.addHeader("WWW-Authenticate", "Bearer error=\"insufficient_scope\"");
            upstream.addHeader("Connection", "close");
            upstream.addHeader("Cache-Control", "no-store, no-cache");
            upstream.addHeader("Pragma", "no-cache");
            StubHttp http = new StubHttp(upstream);
            TraceProxyService service = new TraceProxyService();
            service.configHttpService = http;
            try (Response response = service.get(URI.create("https://example.org/jans-lock/api/v1/audit/trace/records"), "Bearer caller")) {
                assertEquals(response.getStatus(), status);
                assertEquals((byte[]) response.getEntity(), body);
                assertEquals(response.getHeaderString("WWW-Authenticate"), "Bearer error=\"insufficient_scope\"");
                assertNull(response.getHeaderString("Connection"));
                assertEquals(response.getHeaderString("Cache-Control"), "no-store, no-cache");
                assertEquals(response.getHeaderString("Pragma"), "no-cache");
                assertEquals(http.headers.get("Authorization"), "Bearer caller");
            }
        }
    }

    @Test
    public void enforcesResponseSizeWithAndWithoutContentLength() {
        int limit = 8;
        for (boolean knownLength : new boolean[] { true, false }) {
            for (int size : new int[] { limit, limit + 10 }) {
                byte[] body = new byte[size];
                ByteArrayInputStream content = new ByteArrayInputStream(body);
                BasicHttpEntity entity = new BasicHttpEntity();
                entity.setContent(content);
                entity.setContentLength(knownLength ? size : -1);
                BasicHttpResponse upstream = new BasicHttpResponse(HttpVersion.HTTP_1_1, 200, "Lock");
                upstream.setEntity(entity);
                StubHttp http = new StubHttp(upstream);
                TraceProxyService service = new TraceProxyService();
                service.configHttpService = http;
                service.maxResponseBytes = limit;
                try (Response response = service.get(URI.create("https://example.org"), null)) {
                    if (size == limit) {
                        assertEquals(response.getStatus(), 200);
                        assertEquals((byte[]) response.getEntity(), body);
                        assertFalse(http.request.isAborted());
                    } else {
                        assertEquals(response.getStatus(), 502);
                        assertNull(response.getEntity());
                        assertTrue(http.request.isAborted());
                        assertEquals(content.available(), knownLength ? size : size - limit - 1);
                    }
                }
            }
        }
    }

    @Test
    public void unavailableLockReturnsBadGateway() {
        TraceProxyService service = new TraceProxyService();
        service.configHttpService = new StubHttp(null);
        try (Response response = service.get(URI.create("https://example.org"), null)) {
            assertEquals(response.getStatus(), 502);
        }
    }

    @Test
    public void forwardsAllFiveRequestsAndEncodesIdentities() throws Exception {
        CapturingProxy proxy = new CapturingProxy();
        TraceResource resource = new TraceResource();
        inject(resource, "traceProxyService", proxy);
        inject(resource, "configurationService", new ConfigurationService() {
            @Override
            public AppConfiguration find() {
                AppConfiguration config = new AppConfiguration();
                config.setIssuer("https://example.org");
                return config;
            }
        });
        resource.getRecord("Bearer caller", "record/a?b", "producer+id").close();
        assertEquals(proxy.uri.getRawPath(), "/jans-lock/api/v1/audit/trace/records/record%2Fa%3Fb");
        assertEquals(query(proxy), Map.of("producer_id", "producer+id"));
        assertEquals(proxy.authorization, "Bearer caller");

        resource.searchRecords("Bearer caller", "store", "v1", "hash", "app+1", "AUTHORIZATION_DECISION",
                "start time", "end time", 7, 23).close();
        assertEquals(query(proxy), Map.of("policy_store_id", "store", "policy_store_version", "v1", "bundle_hash", "hash",
                "producer_id", "app+1", "event_kind", "AUTHORIZATION_DECISION",
                "received_from", "start time", "received_to", "end time", "start", "7", "count", "23"));
        resource.getExecution("Bearer caller", "execution/id", "authority", 2, 20).close();
        assertTrue(proxy.uri.getRawPath().endsWith("/executions/execution%2Fid"));
        assertEquals(query(proxy), Map.of("execution_authority", "authority", "start", "2", "count", "20"));
        resource.investigateExecutions("Bearer caller", "issuer", "subject", "from", "to", "cursor+/={opaque}", 30).close();
        assertTrue(proxy.uri.getPath().endsWith("/executions"));
        assertEquals(query(proxy), Map.of("person_issuer", "issuer", "person_sub", "subject", "from", "from", "to", "to", "cursor", "cursor+/={opaque}", "count", "30"));
        resource.investigateInvocations("Bearer caller", "type", "id", "from", "to", null, 40).close();
        assertTrue(proxy.uri.getPath().endsWith("/invocations"));
        assertEquals(query(proxy), Map.of("resource_type", "type", "resource_id", "id", "from", "from", "to", "to", "count", "40"));
    }

    private static Map<String, String> query(CapturingProxy proxy) {
        Map<String, String> result = new java.util.HashMap<>();
        for (String part : proxy.uri.getRawQuery().split("&")) {
            String[] pair = part.split("=", 2);
            result.put(pair[0], java.net.URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return result;
    }

    private static void inject(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private static class CapturingProxy extends TraceProxyService {
        URI uri;
        String authorization;

        @Override
        public Response get(URI uri, String authorization) {
            this.uri = uri;
            this.authorization = authorization;
            return Response.ok().build();
        }
    }

    private static class StubHttp extends ConfigHttpService {
        private final HttpResponse upstream;
        Map<String, String> headers;
        HttpGet request;

        StubHttp(HttpResponse upstream) {
            this.upstream = upstream;
        }

        @Override
        public HttpServiceResponse executeGetWithoutRedirects(String uri, Map<String, String> headers) {
            this.headers = headers;
            request = new HttpGet(uri);
            return upstream == null ? null : new HttpServiceResponse(request, upstream);
        }
    }
}
