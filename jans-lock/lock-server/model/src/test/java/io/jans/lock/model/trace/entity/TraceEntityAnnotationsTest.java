/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.trace.entity;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.DataEntry;
import io.jans.orm.annotation.ObjectClass;
import io.jans.orm.annotation.Version;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reflective checks that TRACE entities expose exactly the mutable attributes the TRACE MVP
 * design allows and are tagged with the design's object class names.
 *
 * <p>Written against JUnit 5 rather than the repo's TestNG convention: this module's Surefire
 * setup (see {@code lock-server/pom.xml} surefire pluginManagement) pins the JUnit-Platform
 * provider and does not execute TestNG classes, so a TestNG version of this test would never run
 * (same precedent as {@code TraceConfigurationTest}).
 *
 * @author Janssen Project
 */
public class TraceEntityAnnotationsTest {

    private static Set<String> mutableAttributeNames(Class<?> entityClass) {
        Set<String> mutable = new HashSet<>();
        for (Field field : entityClass.getDeclaredFields()) {
            AttributeName attributeName = field.getAnnotation(AttributeName.class);
            if (attributeName == null) {
                continue;
            }
            if (!attributeName.ignoreDuringUpdate()) {
                mutable.add(attributeName.name());
            }
        }
        return mutable;
    }

    @Test
    public void testRecordEntry_onlyFlagsAreUpdatable() {
        Set<String> expected = new HashSet<>(
                Arrays.asList("jansTraceCoverageGap", "jansTraceChainLinkFailure", "jansTraceEquivocation"));

        assertEquals(expected, mutableAttributeNames(TraceRecordEntry.class));
    }

    @Test
    public void testRecordEntry_indexKeysAreSeparateImmutableColumn() throws Exception {
        AttributeName index = TraceRecordEntry.class.getDeclaredField("indexKeys").getAnnotation(AttributeName.class);
        AttributeName token = TraceRecordEntry.class.getDeclaredField("tokenKeys").getAnnotation(AttributeName.class);

        assertEquals("jansTraceIdxKeys", index.name());
        assertEquals("jansTraceTokenKeys", token.name());
        assertTrue(index.ignoreDuringUpdate());
    }

    @Test
    public void testRecordEntry_retentionAndProducerChainAttributesAreImmutable() throws Exception {
        String[][] expected = {{"retentionKeyMs", "jansTraceRetentionKeyMs"},
                {"removedAtMs", "jansTraceRemovedAtMs"}, {"producerInstanceId", "jansTraceProducerInstanceId"},
                {"producerChainId", "jansTraceProducerChainId"}};
        for (String[] pair : expected) {
            AttributeName annotation = TraceRecordEntry.class.getDeclaredField(pair[0])
                    .getAnnotation(AttributeName.class);
            assertEquals(pair[1], annotation.name());
            assertTrue(annotation.ignoreDuringUpdate());
        }
    }

    @Test
    public void testRecordRetentionEntry_onlyRetainedContentAndRetentionAttributesAreUpdatable() {
        Set<String> expected = new HashSet<>(Arrays.asList("jansTraceRetentionKeyMs", "jansTraceRemovedAtMs",
                "jansTraceAssertion", "jansTraceTokenKeys", "jansTraceIdxKeys", "jansTracePolicyStoreId",
                "jansTracePolicyStoreVersion", "jansTraceBundleHash"));

        assertEquals(expected, mutableAttributeNames(TraceRecordRetentionEntry.class));
    }

    @Test
    public void testRecordRetentionEntry_mapsRecordObjectClassAndSortsByScanKey() throws Exception {
        assertEquals("jansTraceRecord", TraceRecordRetentionEntry.class.getAnnotation(ObjectClass.class).value());
        assertEquals(Arrays.asList("jansTraceRetentionKeyMs"),
                Arrays.asList(TraceRecordRetentionEntry.class.getAnnotation(DataEntry.class).sortByName()));
        assertTrue(TraceRecordRetentionEntry.class.getDeclaredField("version").isAnnotationPresent(Version.class));
        for (Field field : TraceRecordRetentionEntry.class.getDeclaredFields()) {
            AttributeName attributeName = field.getAnnotation(AttributeName.class);
            if (attributeName != null) {
                assertTrue(TraceRecordEntry.class.getDeclaredField(field.getName()).getAnnotation(AttributeName.class)
                        .name().equals(attributeName.name()), field.getName());
            }
        }
    }

    @Test
    public void testReceiptEntry_onlyStateIsUpdatable() {
        assertEquals(new HashSet<>(Arrays.asList("jansTraceReceiptState")),
                mutableAttributeNames(TraceReceiptEntry.class));
    }

    @Test
    public void testProducerKeyEntry_onlyRevokedAtIsUpdatable() {
        assertEquals(new HashSet<>(Arrays.asList("jansTraceRevokedAt")),
                mutableAttributeNames(TraceProducerKeyEntry.class));
    }

    @Test
    public void testChainEntry_nothingUpdatable() {
        assertTrue(mutableAttributeNames(TraceChainEntry.class).isEmpty());
    }

    @Test
    public void testObjectClassNames_matchDesign() {
        assertEquals("jansTraceRecord", TraceRecordEntry.class.getAnnotation(ObjectClass.class).value());
        assertEquals("jansTraceReceipt", TraceReceiptEntry.class.getAnnotation(ObjectClass.class).value());
        assertEquals("jansTraceChain", TraceChainEntry.class.getAnnotation(ObjectClass.class).value());
        assertEquals("jansTraceProducerKey", TraceProducerKeyEntry.class.getAnnotation(ObjectClass.class).value());
    }

    @Test
    public void testVerification_jacksonPropertyNames_matchSnakeCase() throws Exception {
        TraceVerification verification = new TraceVerification();
        verification.setSignatureValid(true);
        verification.setKeyId("kid-1");
        verification.setVerifiedAtMs(1_700_000_000_000L);
        verification.setAlgorithm("Ed25519");

        ObjectMapper mapper = new ObjectMapper();
        JsonNode node = mapper.valueToTree(verification);

        Set<String> fieldNames = new HashSet<>();
        node.fieldNames().forEachRemaining(fieldNames::add);

        assertEquals(new HashSet<>(Arrays.asList("signature_valid", "key_id", "verified_at", "algorithm")),
                fieldNames);
    }

    @Test
    public void testVerification_newMembers_serializedWhenSetAndLegacyJsonDeserializesWithNulls() throws Exception {
        TraceVerification verification = new TraceVerification();
        verification.setSignatureValid(true);
        verification.setKeyId("kid-1");
        verification.setVerifiedAtMs(1_700_000_000_000L);
        verification.setAlgorithm("Ed25519");
        verification.setKeyThumbprint("sha256:" + "a".repeat(64));
        verification.setKeyAuthorized(Boolean.TRUE);

        ObjectMapper mapper = new ObjectMapper();
        JsonNode node = mapper.valueToTree(verification);

        assertEquals("sha256:" + "a".repeat(64), node.get("key_thumbprint").asText());
        assertEquals(true, node.get("key_authorized").asBoolean());

        TraceVerification legacy = mapper.readValue(
                "{\"signature_valid\":true,\"key_id\":\"kid-1\",\"verified_at\":1,\"algorithm\":\"Ed25519\"}",
                TraceVerification.class);
        assertEquals(null, legacy.getKeyThumbprint());
        assertEquals(null, legacy.getKeyAuthorized());
    }

}
