/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.ads;

import static io.jans.agama.engine.AgamaTestSupport.entryManager;
import static io.jans.agama.engine.AgamaTestSupport.inject;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Queue;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jans.ads.model.Deployment;
import io.jans.ads.model.DeploymentDetails;
import io.jans.agama.engine.service.AgamaPersistenceService;
import io.jans.agama.engine.service.LabelsService;
import io.jans.agama.model.Flow;
import io.jans.orm.PersistenceEntryManager;
import org.apache.commons.io.FileUtils;
import org.slf4j.LoggerFactory;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class DeployerArchiveTest {

    private static final String DEPLOYMENTS = "ou=deployments,ou=agama,o=jans";
    private static final String ID = "binary-test";
    private static final String DN = "jansId=" + ID + "," + DEPLOYMENTS;

    private Deployer deployer;
    private Deployer receivingNode;
    private Path root;
    private Path deployedFiles;
    private Path syncedFiles;
    private Deployment deployment;
    private Queue<List<Deployment>> pendingSearchResults;
    private String persistenceType;

    @BeforeMethod
    public void setUp() throws Exception {
        root = Files.createTempDirectory("agama-archive-test");
        deployedFiles = Files.createDirectory(root.resolve("deployer"));
        syncedFiles = Files.createDirectory(root.resolve("receiver"));
        pendingSearchResults = new ArrayDeque<>();
        persistenceType = "sql";
        PersistenceEntryManager persistence = entryManager((proxy, method, args) -> {
            switch (method.getName()) {
                case "getPersistenceType":
                    assertEquals(args[0], DN);
                    return persistenceType;
                case "findEntries":
                    assertEquals(args[0], DEPLOYMENTS);
                    return pendingSearchResults.remove();
                case "find":
                    assertEquals(args[0], DN);
                    if (args[2] != null) {
                        assertEquals((String[]) args[2], "sql".equals(persistenceType)
                                ? new String[] { Deployment.ASSETS_ATTR, Deployment.BINARY_ASSETS_ATTR }
                                : new String[] { Deployment.ASSETS_ATTR });
                    }
                    return deployment;
                case "merge":
                    if (((Deployment) args[0]).isTaskActive()) {
                        assertNull(deployment.getAssets());
                        assertNull(deployment.getBinaryAssets());
                    }
                    return null;
                case "persist":
                    return null;
                default:
                    throw new AssertionError(method);
            }
        });
        deployer = node(deployedFiles, persistence);
        receivingNode = node(syncedFiles, persistence);
    }

    private static Deployer node(Path directory, PersistenceEntryManager persistence) throws Exception {
        Deployer node = new Deployer(directory.toString());
        inject(node, "entryManager", persistence);
        inject(node, "logger", LoggerFactory.getLogger(Deployer.class));
        inject(node, "mapper", new ObjectMapper());
        inject(node, "aps", new AgamaPersistenceService() {
            @Override
            public Flow getFlow(String flowName, boolean full) {
                return null;
            }
        });
        inject(node, "lbls", new LabelsService() {
            @Override
            public void addLabels(String path) {
            }
        });
        var init = Deployer.class.getDeclaredMethod("init");
        init.setAccessible(true);
        init.invoke(node);
        return node;
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws Exception {
        if (root != null) {
            FileUtils.deleteDirectory(root.toFile());
        }
    }

    @DataProvider
    public Object[][] archiveFormats() {
        return new Object[][] { { "sql", false }, { "sql", true }, { "ldap", false } };
    }

    @Test(dataProvider = "archiveFormats")
    public void deploysAndSyncsStoredArchives(String type, boolean binaryUpload) throws Exception {
        persistenceType = type;
        deployment = newDeployment();
        deployment.storeAssets(archive("code/com.example.test.flow",
                "Flow com.example.test\n    Basepath \"\"\nFinish true\n", "web/sample.txt", "test content"), binaryUpload);
        pendingSearchResults.addAll(List.of(List.of(deployment), List.of(deployment), List.of()));

        deployer.process();

        assertNull(deployment.getDetails().getError());
        assertNotNull(deployment.getFinishedAt());
        if ("sql".equals(type)) {
            assertNotNull(deployment.getBinaryAssets());
            assertNull(deployment.getAssets());
        } else {
            assertNull(deployment.getBinaryAssets());
            assertNotNull(deployment.getAssets());
        }
        String path = "ftl/" + deployment.getDetails().getFolders().get(0) + "/sample.txt";
        assertEquals(Files.readString(deployedFiles.resolve(path)), "test content");

        receivingNode.process();
        assertEquals(Files.readString(syncedFiles.resolve(path)), "test content");
    }

    @Test
    public void syncsAnExistingBase64Zip() throws Exception {
        deployment = newDeployment();
        deployment.setFinishedAt(new Date());
        deployment.storeAssets(archive("ftl/project/sample.txt", "legacy ZIP"), false);
        pendingSearchResults.addAll(List.of(List.of(deployment), List.of()));

        receivingNode.process();

        assertEquals(Files.readString(syncedFiles.resolve("ftl/project/sample.txt")), "legacy ZIP");
    }

    private static Deployment newDeployment() {
        Deployment deployment = new Deployment();
        deployment.setDn(DN);
        deployment.setId(ID);
        deployment.setCreatedAt(new Date());
        deployment.setDetails(new DeploymentDetails());
        deployment.getDetails().getProjectMetadata().setProjectName("Test project");
        return deployment;
    }

    private static byte[] archive(String... entries) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            for (int i = 0; i < entries.length; i += 2) {
                zip.putNextEntry(new ZipEntry(entries[i]));
                zip.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }
}
