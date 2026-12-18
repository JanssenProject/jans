/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.impl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jans.orm.model.AttributeData;
import io.jans.orm.model.AttributeDataModification;
import io.jans.orm.model.fido2.Fido2RegistrationData;
import io.jans.orm.model.fido2.Fido2RegistrationEntry;
import org.junit.jupiter.api.Test;

class Fido2RegistrationEntryMappingTest {

    @Test
    void mergeStoresRawCoseKeyOutsideRegistrationJsonAfterApiSerialization() throws Exception {
        var entryManager = new FakeVersionEntryManager();
        var data = new Fido2RegistrationData();
        var entry = new Fido2RegistrationEntry();
        entry.setDn("jansId=test,ou=fido2_register,inum=test,ou=people,o=jans");
        entry.setRegistrationData(data);
        entryManager.persist(entry);

        byte[] key = { (byte) 0xff, 1, 2 };
        entry.storeCosePublicKey(key, true);
        data.setPublicKeyId("credential-id");

        var mapper = new ObjectMapper();
        var apiJson = mapper.valueToTree(entry);
        assertEquals("_wEC", apiJson.path("registrationData").path("uncompressedECPoint").asText());
        assertFalse(apiJson.has("cosePublicKey"));

        entryManager.merge(entry);
        var updates = entryManager.lastMergeModifications.stream()
                .map(AttributeDataModification::getAttribute)
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(AttributeData::getName, Function.identity()));

        var binary = updates.get("jansCosePublicKey");
        assertTrue(binary.getBinaryValue());
        assertArrayEquals(key, (byte[]) binary.getValue());
        var storedJson = mapper.readTree((String) updates.get("jansRegistrationData").getValue());
        assertEquals("credential-id", storedJson.path("publicKeyId").asText());
        assertFalse(storedJson.hasNonNull("uncompressedECPoint"));
    }
}
