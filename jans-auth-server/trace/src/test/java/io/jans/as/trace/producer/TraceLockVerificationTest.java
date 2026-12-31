/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import io.jans.as.trace.AuthTraceServiceImpl;
import io.jans.as.trace.TraceTestCache;
import io.jans.lock.trace.crypto.bc.CanonicalHashes;
import io.jans.lock.trace.crypto.bc.Ed25519Verifier;
import io.jans.lock.trace.crypto.bc.JcsCanonicalizer;

/** Capture the actual POST bodies. Lock's AuthTraceProducerIT ingests the same bytes and public key. */
public class TraceLockVerificationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.ofEpochSecond(1_700_000_000L);
    private static final String OPAQUE = "opaque-access-credential";

    private Path dir;
    private AppConfiguration config;
    private KeyPair key;
    private TraceTestCache cache;
    private TraceEmitter emitter;
    private TraceLockTransport transport;
    private Queue<Runnable> jobs;
    private List<String> posted;

    @BeforeMethod
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("auth-trace");
        config = TraceFakes.configured(dir);
        config.setTraceEmitTokenExchangeBootstrap(true);
        config.setIdTokenLifetime(3600);
        cache = new TraceTestCache();
        key = TraceTestKeys.newKeyPair();
        jobs = new ConcurrentLinkedQueue<>();
        posted = new ArrayList<>();
        transport = new TraceLockTransport(new TraceFakes.FakeTokenService());
        transport.sleeper = millis -> { };
        transport.poster = (url, token, body) -> {
            posted.add(body);
            return new TraceLockTransport.PostResult(201, null, null);
        };
        emitter = new TraceEmitter(config, new TraceFakes.FakeEncryption(), transport);
        emitter.clock = Clock.fixed(NOW, ZoneOffset.UTC);
        emitter.delivery = jobs::add;
        emitter.keySupplier = settings -> key.getPrivate();
        emitter.endpointResolver = url -> "https://lock.example.org/audit/trace";
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws Exception {
        if (emitter != null) {
            emitter.shutdown();
        }
        TraceTestFiles.deleteRecursively(dir);
    }

    // Only the shared cache connects login, ID-JAG issuance and redemption on separate instances.
    private String loginAndExchange(String user) {
        String issuer = config.getIssuer();
        String sid = "sid-" + user;
        Date time = Date.from(NOW);
        AuthTraceServiceImpl login = cache.newRequest(config, emitter);
        String id = login.prepareAuthentication(new HashMap<>(), time);
        String account = fingerprint("internal-" + user);
        login.onAuthenticated(new AuthenticationTraceData().setRecordId(id).setSessionId(sid)
                .setSubject(user).setUserFingerprint(account).setAcr("passkey").setAuthenticationTime(time));
        login.onIdTokenIssued(new IdTokenTraceData().setJti("id-" + user).setSessionId(sid)
                .setRecordId(id).setSubject(user).setUserFingerprint(account).setAuthenticationTime(time));
        cache.newRequest(config, emitter).onIdJagIssued(new IdJagTraceData().setIssuer(issuer)
                .setJti("jag-" + user).setIdTokenIssuer(issuer).setIdTokenJti("id-" + user)
                .setSessionId(sid).setAuthenticationTime(time).setDigest(fingerprint("assertion-" + user)));
        return id;
    }

    private static String fingerprint(String value) {
        return TraceHashes.sha256Prefixed(value.getBytes(StandardCharsets.UTF_8));
    }

    private ExecutionStartedTraceData prepare(AuthTraceServiceImpl request, String user) {
        String issuer = config.getIssuer();
        Map<String, String> pair = request.beforeIdJagAccessToken(issuer, "jag-" + user, fingerprint("assertion-" + user),
                fingerprint("internal-" + user), "agent-" + user);
        assertEquals(pair.size(), 2);
        ExecutionStartedTraceData data = new ExecutionStartedTraceData().setExecutionAttributes(pair)
                .setAccessTokenIssuer(issuer).setClientId("agent-" + user).setGrantedScopes(List.of("reports.read"))
                .setAudiences(List.of("https://reports.example.org")).setExpirationEpochSeconds(NOW.getEpochSecond() + 300);
        return "alice".equals(user) ? data.setAccessTokenJti("access-alice") : data.setAccessTokenFingerprint(fingerprint(OPAQUE));
    }

    private String redeem(String user, CyclicBarrier ready) throws Exception {
        AuthTraceServiceImpl request = cache.newRequest(config, emitter);
        ExecutionStartedTraceData data = prepare(request, user);
        ready.await(10, TimeUnit.SECONDS);
        request.afterIdJagAccessToken(data);
        request.afterIdJagAccessToken(data);
        return data.getExecutionAttributes().get("trace_execution_id");
    }

    @Test
    public void signedRecordsVerifyWithLockCodeAndChainByLockDigest() throws Exception {
        String alice = loginAndExchange("alice");
        String bob = loginAndExchange("bob");
        assertEquals(jobs.size(), 2);
        CyclicBarrier ready = new CyclicBarrier(2);
        FutureTask<String> other = new FutureTask<>(() -> redeem("bob", ready));
        new Thread(other).start();
        String jwtId = redeem("alice", ready);
        String opaqueId = other.get(10, TimeUnit.SECONDS);
        assertNotEquals(jwtId, opaqueId);
        assertTrue(posted.isEmpty());
        assertEquals(jobs.size(), 4);
        jobs.forEach(Runnable::run);
        assertEquals(posted.size(), 4);

        Set<String> sponsors = new HashSet<>();
        Ed25519Verifier verifier = new Ed25519Verifier();
        String previous = TraceChainState.ZERO_HASH;
        String chain = MAPPER.readTree(posted.get(0)).at("/producer_chain/producer_chain_id").asText();
        for (int i = 0; i < posted.size(); i++) {
            ObjectNode record = (ObjectNode) MAPPER.readTree(posted.get(i));
            byte[] signed = JcsCanonicalizer.canonicalizeToUtf8(JcsCanonicalizer.withoutField(record, "signature"));
            byte[] signature = Base64.getUrlDecoder().decode(record.get("signature").asText());
            assertTrue(verifier.verify(key.getPublic(), signed, signature));
            assertEquals(TraceCanonicalizer.canonicalString(record), JcsCanonicalizer.canonicalize(record));
            assertEquals(record.at("/producer_chain/sequence_number").asInt(), i + 1);
            assertEquals(record.at("/producer_chain/producer_chain_id").asText(), chain);
            assertEquals(record.at("/producer_chain/prev_record_hash").asText(), previous);
            previous = CanonicalHashes.sha256PrefixedOfJcs(record);
            assertEquals(record.at("/trace/signed_at").asLong(), NOW.getEpochSecond());
            assertEquals(record.path("kid").asText(), "auth-trace-1");
            assertEquals(record.at("/trace/event_kind").asText(), i < 2 ? "AUTHENTICATION_EVENT" : "EXECUTION_STARTED");
            if (i < 2) {
                assertEquals(record.path("record_id").asText(), i == 0 ? alice : bob);
            } else {
                String user = record.at("/trace/subject/human_sponsor/sub").textValue();
                sponsors.add(user);
                boolean jwt = "alice".equals(user);
                assertEquals(record.at("/parent_record_ids/0/record_id").asText(), jwt ? alice : bob);
                assertEquals(record.at("/trace/trace_execution_id").asText(), jwt ? jwtId : opaqueId);
                assertEquals(record.at("/trace/session_id").asText(), "sid-" + user);
                JsonNode bootstrap = record.at("/trace/event/bootstrap");
                assertEquals(bootstrap.at("/source_token_ref/jti").asText(), "jag-" + user);
                assertEquals(bootstrap.at("/upstream_token_ref/jti").asText(), "id-" + user);
                assertEquals(bootstrap.path("source_token_fingerprint").asText(), fingerprint("assertion-" + user));
                assertEquals(bootstrap.at(jwt ? "/issued_token_ref/jti" : "/issued_token_ref/fingerprint").asText(),
                        jwt ? "access-alice" : fingerprint(OPAQUE));
            }
        }
        assertEquals(sponsors, Set.of("alice", "bob"));
        assertEquals(emitter.failedDeliveries(), 0L);
        for (String secret : List.of("assertion-", OPAQUE, "internal-", fingerprint("internal-alice"),
                fingerprint("internal-bob"), config.getTraceClientPassword(), config.getTraceSigningKeyPassword())) {
            assertFalse(posted.toString().contains(secret));
        }
        String path = System.getProperty("trace.auth.fixture");
        if (path != null) {
            ObjectNode fixture = MAPPER.createObjectNode().put("publicKey", key.getPublic().getEncoded());
            fixture.set("records", MAPPER.valueToTree(posted));
            Files.writeString(Path.of(path), fixture.toString());
        }
    }

    @Test
    public void queueRejectionConsumesOnlyTheBootstrapAndPreservesTheIssuedPair() {
        loginAndExchange("alice");
        AuthTraceServiceImpl request = cache.newRequest(config, emitter);
        ExecutionStartedTraceData data = prepare(request, "alice");
        Map<String, String> issued = Map.copyOf(data.getExecutionAttributes());
        emitter.delivery = job -> { throw new RejectedExecutionException(); };
        request.afterIdJagAccessToken(data);
        request.afterIdJagAccessToken(data);
        assertEquals(data.getExecutionAttributes(), issued);
        assertEquals(request.skippedBootstraps(AuthTraceServiceImpl.BootstrapSkip.NOT_QUEUED), 1L);
        assertEquals(emitter.droppedRecords(), 1L);
        assertEquals(jobs.size(), 1);
    }

    @Test
    public void exhaustedDeliveryRetriesSendIdenticalBytesWithoutASecondBootstrap() throws Exception {
        loginAndExchange("bob");
        jobs.remove().run();
        posted.clear();
        transport.poster = (url, token, body) -> {
            posted.add(body);
            return new TraceLockTransport.PostResult(503, null, null);
        };
        AuthTraceServiceImpl request = cache.newRequest(config, emitter);
        ExecutionStartedTraceData data = prepare(request, "bob");
        request.afterIdJagAccessToken(data);
        assertTrue(posted.isEmpty());
        jobs.remove().run();
        request.afterIdJagAccessToken(data);
        assertTrue(jobs.isEmpty());
        assertEquals(emitter.failedDeliveries(), 1L);
        assertEquals(emitter.droppedRecords(), 0L);
        assertEquals(posted.size(), TraceLockTransport.MAX_ATTEMPTS);
        assertEquals(posted.stream().distinct().count(), 1L);
        JsonNode record = MAPPER.readTree(posted.get(0));
        assertEquals(record.at("/producer_chain/sequence_number").asInt(), 2);
        data.getExecutionAttributes().forEach((name, value) -> assertEquals(record.get("trace").get(name).asText(), value));
    }
}
