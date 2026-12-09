/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.service.document.store;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jans.service.document.store.model.Document;
import io.jans.service.document.store.provider.DBDocumentStoreProvider;
import io.jans.service.test.orm.InMemoryEntryManager;
import org.apache.commons.codec.binary.Base64InputStream;
import org.testng.annotations.Test;

public class DocumentBinaryStorageTest {

    @Test
    public void preservesTextLegacyBinaryAndAssetJson() throws Exception {
        InMemoryEntryManager store = new InMemoryEntryManager();
        DBDocumentStoreProvider provider = new DBDocumentStoreProvider();
        provider.configure(null, store.getEntryManager());

        String text = "dGV4dA==";
        provider.saveDocument("plain.txt", null, text, StandardCharsets.UTF_8, "test");
        assertEquals(provider.readDocument("plain.txt", StandardCharsets.UTF_8), text);

        byte[] content = new byte[120];
        content[0] = (byte) 0xff;
        String legacyContent;
        try (InputStream encoded = new Base64InputStream(new ByteArrayInputStream(content), true)) {
            legacyContent = new String(encoded.readAllBytes(), StandardCharsets.US_ASCII);
        }
        provider.saveDocument("legacy.bin", null, legacyContent, StandardCharsets.US_ASCII, "test");
        provider.saveBinaryDocumentStream("binary.bin", null, new ByteArrayInputStream(content), "test");
        assertEquals(readBinary(provider, "legacy.bin"), content);
        assertEquals(readBinary(provider, "binary.bin"), content);

        Document stored = store.getAll(Document.class).stream()
                .filter(document -> "binary.bin".equals(document.getFileName()))
                .findFirst().orElseThrow();
        assertEquals(stored.getBinaryDocument(), content);
        assertNull(stored.getDocument());
        ObjectMapper mapper = new ObjectMapper();
        JsonNode asset = mapper.valueToTree(stored);
        assertEquals(asset.get("document").asText(), legacyContent);
        assertFalse(asset.has("binaryDocument"));
    }

    private static byte[] readBinary(DBDocumentStoreProvider provider, String name) throws Exception {
        try (InputStream stream = provider.readBinaryDocumentAsStream(name)) {
            return stream.readAllBytes();
        }
    }
}
