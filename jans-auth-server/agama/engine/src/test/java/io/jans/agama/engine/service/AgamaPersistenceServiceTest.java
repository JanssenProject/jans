/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.agama.engine.service;

import static io.jans.agama.engine.AgamaTestSupport.entryManager;
import static io.jans.agama.engine.AgamaTestSupport.inject;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.expectThrows;

import java.io.IOException;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import io.jans.agama.engine.misc.FlowUtils;
import io.jans.agama.engine.model.FlowResult;
import io.jans.agama.engine.model.FlowRun;
import io.jans.agama.engine.model.FlowStatus;
import io.jans.agama.engine.serialize.ContinuationSerializer;
import io.jans.util.Pair;
import org.apache.commons.codec.digest.HmacUtils;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContinuationPending;
import org.mozilla.javascript.NativeContinuation;
import org.mozilla.javascript.Script;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.slf4j.LoggerFactory;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class AgamaPersistenceServiceTest {

    private static final String RUNS = AgamaPersistenceService.AGAMA_FLOWRUNS_BASE;
    private static final String RUN_DN = "jansId=test," + RUNS;

    private static final HmacUtils HMAC = new HmacUtils("HmacSHA512", "test-key");

    private final ContinuationSerializer serializer = new ContinuationSerializer();
    private AgamaPersistenceService service;
    private String persistenceType;
    private FlowRun run;

    @BeforeMethod
    public void setUp() throws Exception {
        persistenceType = "sql";
        run = new FlowRun();
        run.setDn(RUN_DN);
        run.setId("test");
        run.setStatus(new FlowStatus());
        run.setDeletableAt(new Date(2_000_000_000_000L));
        inject(serializer, "actionService", new ActionService() {
            @Override
            public Class<?> classFromName(String name) throws ClassNotFoundException {
                return Class.forName(name);
            }
        });

        service = new AgamaPersistenceService();
        inject(service, "contSerializer", serializer);
        inject(service, "logger", LoggerFactory.getLogger(AgamaPersistenceService.class));
        inject(service, "flowUtils", new FlowUtils() {
            @Override
            public String hash(byte[] message) {
                return HMAC.hmacHex(message);
            }
        });
        inject(service, "entryManager", entryManager((proxy, method, args) -> {
            switch (method.getName()) {
                case "getPersistenceType":
                    assertEquals(args[0], RUN_DN);
                    return persistenceType;
                case "findEntries":
                    assertEquals(args[0], RUNS);
                    if (List.of((String[]) args[3]).contains(FlowRun.ATTR_NAMES.HASH)) {
                        assertEquals(List.of((String[]) args[3]).contains(FlowRun.ATTR_NAMES.CONTINUATION),
                                "sql".equals(persistenceType));
                    }
                    return List.of(run);
                case "merge":
                    return null;
                default:
                    throw new AssertionError(method);
            }
        }));
    }

    @DataProvider
    public Object[][] persistenceTypes() {
        return new Object[][] { { "sql" }, { "ldap" } };
    }

    @Test(dataProvider = "persistenceTypes")
    public void resumesExistingAndNewContinuationsAndClearsFinishedState(String type) throws Exception {
        persistenceType = type;
        Date expiration = run.getDeletableAt();
        try (Context context = Context.enter()) {
            context.setOptimizationLevel(-1);
            Scriptable scope = context.initStandardObjects();
            ScriptableObject.putProperty(scope, "pause", new PauseFunction());
            Script script = context.compileString("pause() + 2;", "pause-test", 1, null);
            NativeContinuation paused = (NativeContinuation) expectThrows(ContinuationPending.class,
                    () -> context.executeScriptWithContinuations(script, scope)).getContinuation();

            byte[] oldBytes = serializer.save(scope, paused);
            run.setEncodedContinuation(Base64.getEncoder().encodeToString(oldBytes));
            run.setHash(HMAC.hmacHex(oldBytes));
            assertResumes(context);

            service.saveState("test", run.getStatus(), paused, scope);
            if ("sql".equals(type)) {
                assertNull(run.getEncodedContinuation());
                assertNotNull(run.getContinuation());
            } else {
                assertNotNull(run.getEncodedContinuation());
                assertNull(run.getContinuation());
            }
            assertResumes(context);
        }

        service.finishFlow("test", new FlowResult());
        assertNull(run.getContinuation());
        assertNull(run.getEncodedContinuation());
        assertNull(run.getHash());
        assertEquals(run.getStatus().getStartedAt(), FlowStatus.FINISHED);
        assertEquals(run.getDeletableAt(), expiration);
    }

    @Test
    public void rejectsChangedBytesBeforeDeserializing() throws Exception {
        var trackingSerializer = new ContinuationSerializer() {
            boolean restoreCalled;

            @Override
            public Pair<Scriptable, NativeContinuation> restore(byte[] data) throws IOException {
                restoreCalled = true;
                return super.restore(data);
            }
        };
        inject(service, "contSerializer", trackingSerializer);
        run.setContinuation(new byte[] { 1, 2, 3 });
        run.setHash(HMAC.hmacHex(new byte[] { 1, 2, 4 }));

        IOException error = expectThrows(IOException.class, () -> service.getContinuation("test"));

        assertEquals(error.getMessage(), "Serialized continuation has been altered");
        assertFalse(trackingSerializer.restoreCalled);
    }

    private void assertResumes(Context context) throws IOException {
        var restored = service.getContinuation("test");
        Object result = context.resumeContinuation(restored.getSecond(), restored.getFirst(), 40);
        assertEquals(Context.toNumber(result), 42.0);
    }

    private static final class PauseFunction extends BaseFunction {
        private static final long serialVersionUID = 1L;

        @Override
        public Object call(Context context, Scriptable scope, Scriptable thisObject, Object[] args) {
            throw context.captureContinuation();
        }
    }
}
