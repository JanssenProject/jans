/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.lock.client.trace.TraceAssertions;
import io.jans.lock.client.trace.TraceRecords;
import io.jans.lock.client.trace.TraceSigningKey;

/**
 * HTTP and fixture helpers for TRACE tests that run against a deployed Lock Server: API discovery,
 * client-credentials tokens, producer key and chain registration, and a chain cursor that signs
 * records in sequence. A test class skips itself with {@link #assumeTraceClient()} when no stand
 * profile is selected.
 */
abstract class BaseTraceStandTest extends BaseLockClientTest {

	static final ObjectMapper MAPPER = new ObjectMapper();

	static final String SCOPE_PREFIX = "https://jans.io/oauth/lock/";

	static final String[] ALL_EVENT_KINDS = { "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT",
			"AUTHENTICATION_EVENT", "EXECUTION_STARTED" };

	private static final String DEFAULT_API_BASE_PATH = "/jans-lock/api/v1";
	private static final String HEALTH_ENDPOINT_SUFFIX = "/audit/health";

	private HttpClient client;
	private String apiBasePath = DEFAULT_API_BASE_PATH;
	private JsonNode wellKnownTrace = MAPPER.createObjectNode();

	/** Per-chain sequence state: the next sequence number and the digest of the last signed record. */
	static final class Chain {

		final String instanceId;
		final String chainId;
		long nextSequence = 1L;
		String prevRecordHash = TraceAssertions.ZERO_HASH;

		Chain(String instanceId, String chainId) {
			this.instanceId = instanceId;
			this.chainId = chainId;
		}

		/** Signs {@code builder} at the next position of this chain and advances the chain. */
		String sign(TraceRecords.Builder builder, TraceSigningKey key) {
			String signed = builder.chain(instanceId, chainId, nextSequence, prevRecordHash).sign(key);
			nextSequence++;
			prevRecordHash = TraceAssertions.contentDigest(signed);
			return signed;
		}

	}

	void assumeTraceClient() {
		assumeTrue(hasTraceClient(),
				"No real server/TRACE client configured (-Dcfg=<profile> with trace.client.id/secret); skipping, see profiles/default/README.md");
		if (client == null) {
			client = newTestHttpClient();
			discover();
		}
	}

	private void discover() {
		try {
			HttpResponse<String> response = client.send(
					HttpRequest.newBuilder(URI.create(baseUrl() + "/.well-known/lock-server-configuration")).GET().build(),
					HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() == 200) {
				String health = MAPPER.readTree(response.body()).path("audit").path("health_endpoint").asText("");
				String path = health.isEmpty() ? "" : URI.create(health).getPath();
				if (path.endsWith(HEALTH_ENDPOINT_SUFFIX)) {
					apiBasePath = path.substring(0, path.length() - HEALTH_ENDPOINT_SUFFIX.length());
				}
			}
			HttpResponse<String> trace = client.send(
					HttpRequest.newBuilder(URI.create(baseUrl() + "/.well-known/govops-trace-configuration")).GET().build(),
					HttpResponse.BodyHandlers.ofString());
			if (trace.statusCode() == 200) {
				wellKnownTrace = MAPPER.readTree(trace.body()).path("audit");
			}
		} catch (Exception ex) {
			throw new IllegalStateException("Cannot reach " + baseUrl(), ex);
		}
	}

	/** @return an access token that carries every {@code trace.<name>} scope listed, failing the test when the client lacks one */
	String token(String... names) throws Exception {
		String name = String.join(" ", names);
		StringBuilder scope = new StringBuilder();
		for (String each : names) {
			if (scope.length() > 0) {
				scope.append(' ');
			}
			scope.append(SCOPE_PREFIX).append(each);
		}
		String body = "grant_type=client_credentials&scope=" + URLEncoder.encode(scope.toString(), StandardCharsets.UTF_8);
		String basicAuth = Base64.getEncoder().encodeToString((URLEncoder.encode(traceClientId(), StandardCharsets.UTF_8) + ":"
				+ URLEncoder.encode(traceClientSecret(), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
		HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + "/jans-auth/restv1/token"))
				.header("Authorization", "Basic " + basicAuth)
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(body)).build();
		HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, response.statusCode(), "No " + name + " token; is the client granted that scope?");
		String token = MAPPER.readTree(response.body()).path("access_token").asText(null);
		assertNotNull(token, "No access_token in the " + name + " token response");
		return token;
	}

	String endpoint(String wellKnownKey, String fallbackPath) {
		String advertised = wellKnownTrace.path(wellKnownKey).asText("");
		return advertised.isEmpty() ? baseUrl() + apiBasePath + fallbackPath : advertised;
	}

	HttpResponse<String> registerProducerKey(String adminToken, String producerId, String kid, TraceSigningKey key,
			String... eventKinds) throws Exception {
		var body = MAPPER.createObjectNode();
		body.put("producer_id", producerId);
		body.put("kid", kid);
		var jwk = body.putObject("public_key_jwk");
		key.publicJwk().forEach(jwk::put);
		var kinds = body.putArray("authorized_event_kinds");
		for (String kind : eventKinds) {
			kinds.add(kind);
		}
		body.put("valid_from", "2020-01-01T00:00:00Z");
		body.putNull("valid_until");
		return post(baseUrl() + apiBasePath + "/audit/trace/admin/producer-keys", body.toString(), adminToken);
	}

	HttpResponse<String> registerProducerChain(String adminToken, String producerId, String instanceId,
			String chainId) throws Exception {
		var body = MAPPER.createObjectNode();
		body.put("producer_id", producerId);
		body.put("producer_instance_id", instanceId);
		body.put("producer_chain_id", chainId);
		return post(baseUrl() + apiBasePath + "/audit/trace/admin/producer-chains", body.toString(), adminToken);
	}

	HttpResponse<String> post(String url, String jsonBody, String token) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
		if (token != null) {
			builder.header("Authorization", "Bearer " + token);
		}
		return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	HttpResponse<String> get(String url, String token) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).GET();
		if (token != null) {
			builder.header("Authorization", "Bearer " + token);
		}
		return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	static JsonNode json(HttpResponse<String> response) throws Exception {
		return MAPPER.readTree(response.body());
	}

	static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

}
