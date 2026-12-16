package io.jans.ca.plugin.adminui.service.adminui;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.Strings;
import io.jans.as.common.util.AttributeConstants;
import io.jans.as.model.config.adminui.AdminRole;
import io.jans.as.model.config.adminui.RolePermissionMapping;
import io.jans.ca.plugin.adminui.model.adminui.AdminUIPolicyStore;
import io.jans.ca.plugin.adminui.model.adminui.AdminUIResourceScopesMapping;
import io.jans.ca.plugin.adminui.model.auth.GenericResponse;
import io.jans.ca.plugin.adminui.model.exception.ApplicationException;
import io.jans.ca.plugin.adminui.service.config.AUIConfigurationService;
import io.jans.ca.plugin.adminui.utils.AppConstants;
import io.jans.ca.plugin.adminui.utils.CommonUtils;
import io.jans.ca.plugin.adminui.utils.ErrorResponse;
import io.jans.ca.plugin.adminui.utils.security.PolicyToScopeMapper;
import io.jans.configapi.configuration.ConfigurationFactory;
import io.jans.configapi.core.model.adminui.AUIConfiguration;
import io.jans.configapi.util.ApiConstants;
import io.jans.model.SearchRequest;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.PersistenceEntryManager.PERSITENCE_TYPES;
import io.jans.orm.model.PagedResult;
import io.jans.orm.model.SortOrder;
import io.jans.orm.search.filter.Filter;
import uniffi.cedarling_uniffi.Cedarling;
import uniffi.cedarling_uniffi.CedarlingException;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.core.Response;
import org.apache.commons.collections.CollectionUtils;
import org.apache.tika.Tika;
import org.json.JSONObject;
import org.slf4j.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static io.jans.ca.plugin.adminui.utils.AppConstants.INUM;
import static io.jans.ca.plugin.adminui.utils.AppConstants.POLICY_STORE_DN;
import static io.jans.configapi.core.util.Util.escapeLog;

/**
 * Service responsible for managing Admin UI security related operations such as
 * searching, uploading, editing, deleting and synchronizing the Cedarling policy store.
 *
 * <p>This service interacts with:
 * <ul>
 *     <li>The Jans persistence layer, where policy stores are persisted</li>
 *     <li>Admin UI role and permission configuration</li>
 * </ul>
 *
 * <p>It also synchronizes Admin UI role-to-scope mappings from the active policy
 * store held in persistence.</p>
 */

@Singleton
public class AdminUISecurityService {

    @Inject
    Logger log;

    @Inject
    private PersistenceEntryManager entryManager;

    @Inject
    AUIConfigurationService auiConfigurationService;

    @Inject
    ConfigurationFactory configurationFactory;

    @Inject
    AdminUIService adminUIService;

    @Inject
    PolicyToScopeMapper policyToScopeMapper;

    Tika tika = new Tika();

    private static final long MAX_ENTRY_SIZE = 3_000_000; // 3 MB
    private static final long MAX_ARCHIVE_UNCOMPRESSED_SIZE = 30_000_000; // 30 MB

    private static final ReentrantLock POLICY_STORE_ACTIVATION_LOCK = new ReentrantLock();

    private static final String TRUSTED_ISSUER_FILE = "trusted-issuers/GluuFlexAdminUI.json";
    private static final String TRUSTED_ISSUERS_DIR = "trusted-issuers/";
    private static final String TRUSTED_ISSUERS_ROOT_FILE = "trusted-issuers.json";

    /**
     * Searches persisted policy stores matching the given request.
     *
     * <p>Each filter-assertion value is matched (as a substring) against the inum, status and
     * display name, combined with OR semantics, and the results are paged and sorted according
     * to the request.</p>
     *
     * @param searchRequest the search parameters (filters, paging and sort options)
     * @return a {@link PagedResult} of matching policy stores
     * @throws ApplicationException (HTTP 500) if the underlying persistence query fails
     */
    public PagedResult<AdminUIPolicyStore> searchPolicyStores(SearchRequest searchRequest) throws ApplicationException {
        try {
            Filter searchFilter = null;
            List<Filter> filters = new ArrayList<>();
            if (searchRequest.getFilterAssertionValue() != null && !searchRequest.getFilterAssertionValue().isEmpty()) {

                for (String assertionValue : searchRequest.getFilterAssertionValue()) {
                    String[] targetArray = new String[]{assertionValue};
                    Filter displayNameFilter = Filter.createSubstringFilter(AttributeConstants.DISPLAY_NAME, null,
                            targetArray, null);
                    Filter policyStoreIdFilter = Filter.createSubstringFilter(INUM, null, targetArray, null);
                    Filter statusFilter = Filter.createSubstringFilter(AppConstants.STATUS, null, targetArray, null);
                    filters.add(Filter.createORFilter(policyStoreIdFilter, statusFilter, displayNameFilter));
                }
                searchFilter = Filter.createORFilter(filters);
            }
            log.debug("AdminUIPolicyStore searchFilter:{}", searchFilter);
            return entryManager.findPagedEntries(POLICY_STORE_DN, AdminUIPolicyStore.class, searchFilter, null,
                    searchRequest.getSortBy(), SortOrder.getByValue(searchRequest.getSortOrder()),
                    searchRequest.getStartIndex(), searchRequest.getCount(), searchRequest.getMaxCount());

        } catch (Exception e) {
            log.error(ErrorResponse.RETRIEVE_POLICY_STORE_ERROR.getDescription(), e);
            throw new ApplicationException(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode(), ErrorResponse.RETRIEVE_POLICY_STORE_ERROR.getDescription());
        }
    }

    /**
     * Validates and persists a new policy store.
     *
     * <p>The request is validated (base64 decoding, zip MIME type and trusted-issuer domain
     * check) and, on success, persisted with a freshly generated inum/dn, creation and last-update
     * timestamps, and an {@code inactive} status. Any client-supplied inum, dn, status or
     * timestamps are overwritten by the server.</p>
     *
     * @param adminUIPolicyStore the policy store to create (must contain a valid base64 document)
     * @return a {@link GenericResponse} indicating success
     * @throws ApplicationException (HTTP 500) if validation or persistence fails
     */
    public GenericResponse uploadPolicyStore(AdminUIPolicyStore adminUIPolicyStore) throws ApplicationException {
        try {
            byte[] archive = validateRequest(adminUIPolicyStore);

            log.info("Uploading policy-store : {}", adminUIPolicyStore.getDisplayname());
            String inum = UUID.randomUUID().toString();

            adminUIPolicyStore.setInum(inum);
            adminUIPolicyStore.setDn(getDnForPolicyStore(inum));
            Date now = new Date();
            adminUIPolicyStore.setCreationDate(now);
            adminUIPolicyStore.setJansLastUpd(now);
            adminUIPolicyStore.setJansStatus(AppConstants.STATUS_INACTIVE);
            boolean sql = PERSITENCE_TYPES.sql.name().equals(entryManager.getPersistenceType(adminUIPolicyStore.getDn()));
            adminUIPolicyStore.setBinaryPolicyStore(sql ? archive : null);
            if (sql) {
                adminUIPolicyStore.setPolicyStore(null);
            }
            entryManager.persist(adminUIPolicyStore);

            return CommonUtils.createGenericResponse(true, 200,
                    "Policy store saved successfully.");

        } catch (ApplicationException e) {
            throw e;
        } catch (Exception e) {
            log.error(ErrorResponse.POLICY_STORE_UPLOAD_ERROR.getDescription(), e);
            throw new ApplicationException(
                    Response.Status.INTERNAL_SERVER_ERROR.getStatusCode(),
                    e.getMessage()
            );
        }
    }

    /**
     * Applies editable fields to an existing policy store.
     *
     * <p>Only the display name, description and status are updated; read-only fields (inum, dn,
     * creation date, owner and the policy-store document) are preserved from persistence. If the
     * status is being set to {@code active}, any other currently-active store is demoted to
     * {@code inactive} so that at most one policy store is active at a time.</p>
     *
     * @param inum               the inum of the policy store to edit
     * @param adminUIPolicyStore the source of the editable field values
     * @return a {@link GenericResponse} indicating success
     * @throws ApplicationException with HTTP 400 if the request or inum is invalid, HTTP 404 if
     *                              no store exists for the inum, or HTTP 500 if the update fails
     */
    public GenericResponse editPolicyStore(String inum, AdminUIPolicyStore adminUIPolicyStore) throws ApplicationException {
        try {
            if (adminUIPolicyStore == null || Strings.isNullOrEmpty(inum)) {
                throw new ApplicationException(
                        Response.Status.BAD_REQUEST.getStatusCode(),
                        ErrorResponse.BAD_REQUEST_IN_POLICY_STORE_UPLOAD.getDescription()
                );
            }

            AdminUIPolicyStore existing = getPolicyStoreByInum(inum);
            if (existing == null) {
                throw new ApplicationException(
                        Response.Status.NOT_FOUND.getStatusCode(),
                        ErrorResponse.RETRIEVE_POLICY_STORE_ERROR.getDescription()
                );
            }

            // Apply only the editable fields; read-only fields (inum, dn,
            // creationDate, jansUsrDN, policyStore) are preserved from persistence.
            if (!Strings.isNullOrEmpty(adminUIPolicyStore.getDisplayname())) {
                existing.setDisplayname(adminUIPolicyStore.getDisplayname());
            }
            if (!Strings.isNullOrEmpty(adminUIPolicyStore.getDescription())) {
                existing.setDescription(adminUIPolicyStore.getDescription());
            }
            if (!Strings.isNullOrEmpty(adminUIPolicyStore.getJansStatus())) {
                // Only one policy-store may be active at a time. If this store is being
                // activated, demote any other currently-active store to inactive first.
                if (AppConstants.STATUS_ACTIVE.equalsIgnoreCase(adminUIPolicyStore.getJansStatus())) {
                    activatePolicyStore(existing, inum);
                } else {
                    existing.setJansStatus(adminUIPolicyStore.getJansStatus());
                }
            } else {
                existing.setJansLastUpd(new Date());
            }

            if (!AppConstants.STATUS_ACTIVE.equalsIgnoreCase(adminUIPolicyStore.getJansStatus())) {
                entryManager.merge(existing);
            }

            return CommonUtils.createGenericResponse(true, 200,
                    "Policy store updated successfully.");

        } catch (ApplicationException e) {
            throw e;
        } catch (Exception e) {
            log.error(ErrorResponse.POLICY_STORE_UPDATE_ERROR.getDescription(), e);
            throw new ApplicationException(
                    Response.Status.INTERNAL_SERVER_ERROR.getStatusCode(),
                    e.getMessage()
            );
        }
    }

    private void activatePolicyStore(AdminUIPolicyStore target, String inumToKeep) throws Exception {
        POLICY_STORE_ACTIVATION_LOCK.lock();
        List<AdminUIPolicyStore> demotedStores = new ArrayList<>();
        Map<AdminUIPolicyStore, Date> previousUpdateDates = new IdentityHashMap<>();
        String previousStatus = target.getJansStatus();
        Date previousUpdateDate = target.getJansLastUpd();
        try {
            Filter activeFilter = Filter.createEqualityFilter(AppConstants.STATUS, AppConstants.STATUS_ACTIVE);
            List<AdminUIPolicyStore> activeStores =
                    entryManager.findEntries(POLICY_STORE_DN, AdminUIPolicyStore.class, activeFilter);

            for (AdminUIPolicyStore activeStore : activeStores) {
                if (inumToKeep.equals(activeStore.getInum())) {
                    continue;
                }
                previousUpdateDates.put(activeStore, activeStore.getJansLastUpd());
                activeStore.setJansStatus(AppConstants.STATUS_INACTIVE);
                activeStore.setJansLastUpd(new Date());
                entryManager.merge(activeStore);
                demotedStores.add(activeStore);
            }

            target.setJansStatus(AppConstants.STATUS_ACTIVE);
            target.setJansLastUpd(new Date());
            entryManager.merge(target);
        } catch (Exception e) {
            target.setJansStatus(previousStatus);
            target.setJansLastUpd(previousUpdateDate);
            for (AdminUIPolicyStore demotedStore : demotedStores) {
                demotedStore.setJansStatus(AppConstants.STATUS_ACTIVE);
                demotedStore.setJansLastUpd(previousUpdateDates.get(demotedStore));
                try {
                    entryManager.merge(demotedStore);
                } catch (Exception rollbackException) {
                    log.error("Failed to restore policy-store activation state for '{}'",
                            demotedStore.getInum(), rollbackException);
                }
            }
            throw e;
        } finally {
            POLICY_STORE_ACTIVATION_LOCK.unlock();
        }
    }

    /**
     * Loads a policy store by its inum.
     *
     * @param inum the policy store inum
     * @return the matching {@link AdminUIPolicyStore}, or {@code null} if none exists
     */
    private AdminUIPolicyStore getPolicyStoreByInum(String inum) {
        if (Strings.isNullOrEmpty(inum)) {
            return null;
        }

        try {
            Filter filter = Filter.createEqualityFilter(INUM, inum);
            List<AdminUIPolicyStore> stores = entryManager.findEntries(POLICY_STORE_DN, AdminUIPolicyStore.class, filter, 1);
            return CollectionUtils.isEmpty(stores) ? null : stores.get(0);
        } catch (Exception e) {
            log.error("Failed to fetch policy store for inum: '{}'", inum, e);
            return null;
        }
    }

    /**
     * Deletes the policy store identified by the given inum.
     *
     * @param inum the inum of the policy store to delete
     * @return a {@link GenericResponse} indicating success
     * @throws ApplicationException with HTTP 400 if the inum is blank, or HTTP 404 if no store
     *                              exists for the inum
     */
    public GenericResponse deletePolicyStore(String inum) throws ApplicationException {
        if (Strings.isNullOrEmpty(inum)) {
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.BAD_REQUEST_IN_POLICY_STORE_UPLOAD.getDescription()
            );
        }

        AdminUIPolicyStore existing = getPolicyStoreByInum(inum);
        if (existing == null) {
            throw new ApplicationException(
                    Response.Status.NOT_FOUND.getStatusCode(),
                    ErrorResponse.RETRIEVE_POLICY_STORE_ERROR.getDescription()
            );
        }
        log.info("delete policy-store, INUM : {}", existing.getInum());
        entryManager.remove(existing);

        return CommonUtils.createGenericResponse(true, 200,
                "Policy store deleted successfully.");
    }

    /**
     * Demotes every active policy-store other than {@code inumToKeep} to inactive,
     * enforcing the "only one active policy-store" invariant.
     *
     * @param inumToKeep the inum of the store that is about to become active and must be left untouched
     */
    private void deactivateOtherActivePolicyStores(String inumToKeep) {
        Filter activeFilter = Filter.createEqualityFilter(AppConstants.STATUS, AppConstants.STATUS_ACTIVE);
        List<AdminUIPolicyStore> activeStores =
                entryManager.findEntries(POLICY_STORE_DN, AdminUIPolicyStore.class, activeFilter);

        if (CollectionUtils.isEmpty(activeStores)) {
            return;
        }
        for (AdminUIPolicyStore activeStore : activeStores) {
            if (inumToKeep.equals(activeStore.getInum())) {
                continue;
            }
            log.info("Deactivating previously active policy-store : {}", activeStore.getInum());
            activeStore.setJansStatus(AppConstants.STATUS_INACTIVE);
            activeStore.setJansLastUpd(new Date());
            entryManager.merge(activeStore);
        }
    }

    /**
     * Validates a policy-store upload request.
     *
     * <p>Ensures the request and its base64 document are present, that the decoded bytes are a
     * zip archive Cedarling can initialize, and that every trusted-issuer endpoint matches the
     * configured Admin UI web-server host before Cedarling is initialized.</p>
     *
     * @param adminUIPolicyStore the policy store to validate
     * @return the validated archive bytes
     * @throws ApplicationException with HTTP 400 if the request is missing/malformed, not a zip,
     *                              Cedarling cannot initialize with it, or an issuer endpoint does not match the configured host
     */
    private byte[] validateRequest(AdminUIPolicyStore adminUIPolicyStore) throws ApplicationException {
        if (adminUIPolicyStore == null) {
            log.error(ErrorResponse.BAD_REQUEST_IN_POLICY_STORE_UPLOAD.getDescription());
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.BAD_REQUEST_IN_POLICY_STORE_UPLOAD.getDescription()
            );
        }

        String base64PolicyStore = adminUIPolicyStore.getPolicyStore();
        if (Strings.isNullOrEmpty(base64PolicyStore)) {
            log.error("PolicyStore is null.");
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.BAD_REQUEST_IN_POLICY_STORE_UPLOAD.getDescription()
            );
        }
        if (base64PolicyStore.length() > MAX_ENTRY_SIZE) {
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.POLICY_STORE_UPLOAD_TOO_LARGE.getDescription()
            );
        }

        byte[] zipBytes;
        try {
            zipBytes = Base64.getDecoder().decode(base64PolicyStore);
        } catch (IllegalArgumentException e) {
            log.error(ErrorResponse.BAD_REQUEST_IN_POLICY_STORE_UPLOAD.getDescription(), e);
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.BAD_REQUEST_IN_POLICY_STORE_UPLOAD.getDescription()
            );
        }

        String mimeType = tika.detect(zipBytes);
        if (Strings.isNullOrEmpty(mimeType) || !mimeType.equalsIgnoreCase("application/zip")) {
            log.error(ErrorResponse.UNSUPPORTED_POLICY_STORE_EXTENSION.getDescription());
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.UNSUPPORTED_POLICY_STORE_EXTENSION.getDescription()
            );
        }

        try {
            AUIConfiguration auiConfiguration = auiConfigurationService.getAUIConfiguration();
            validateTrustedIssuerDomains(zipBytes, auiConfiguration.getAuiWebServerHost());

            JSONObject cedarlingConfig = new JSONObject()
                    .put("CEDARLING_APPLICATION_NAME", "AdminUI")
                    .put("CEDARLING_LOG_TYPE", "off")
                    .put("CEDARLING_ID_TOKEN_TRUST_MODE", "never")
                    .put("CEDARLING_JWT_SIG_VALIDATION", "disabled")
                    .put("CEDARLING_JWT_STATUS_VALIDATION", "disabled")
                    .put("CEDARLING_LOG_LEVEL", "INFO");
            ByteBuffer archiveBuffer = ByteBuffer.allocateDirect(zipBytes.length);
            archiveBuffer.put(zipBytes);
            archiveBuffer.flip();
            try (Cedarling cedarling = Cedarling.Companion.loadFromJsonWithArchiveBytes(
                    cedarlingConfig.toString(), archiveBuffer)) {
                cedarling.shutDown();
            }

        } catch (ApplicationException e) {
            throw e;
        } catch (CedarlingException e) {
            log.error("Cedarling initialization failed for uploaded policy-store.", e);
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.POLICY_STORE_INITIALIZATION_ERROR.getDescription() + ": " + e.getMessage()
            );
        }
        return zipBytes;
    }

    /**
     * Validates every trusted issuer's endpoint host before Cedarling initializes the archive.
     *
     * @param zipBytes      the policy-store archive bytes
     * @param webServerHost the configured Admin UI web-server URL whose host must match
     * @throws ApplicationException with HTTP 400 if an endpoint is invalid or its host does not match
     */
    private void validateTrustedIssuerDomains(byte[] zipBytes, String webServerHost)
            throws ApplicationException {
        try {
            URI webServerUri = new URI(webServerHost);
            String expectedDomain = webServerUri.getHost();
            if (expectedDomain == null || expectedDomain.isBlank()) {
                throw new ApplicationException(
                        Response.Status.BAD_REQUEST.getStatusCode(),
                        "Invalid configured Admin UI web-server host"
                );
            }

            long totalUncompressed = 0;
            List<String> localEntryNames = new ArrayList<>();
            List<byte[]> localEntryDigests = new ArrayList<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    String entryName = entry.getName();
                    if (entryName == null || entryName.contains("..") || entryName.startsWith("/")) {
                        throw new ApplicationException(
                                Response.Status.BAD_REQUEST.getStatusCode(),
                                "Invalid policy-store file path"
                        );
                    }
                    localEntryNames.add(entryName);
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    totalUncompressed += drainEntrySafely(
                            zis, MAX_ARCHIVE_UNCOMPRESSED_SIZE - totalUncompressed, digest);
                    localEntryDigests.add(digest.digest());
                }
            }

            boolean adminUiIssuerFound = validateCentralDirectoryEntries(
                    zipBytes, localEntryNames, localEntryDigests, expectedDomain);

            if (!adminUiIssuerFound) {
                throw new ApplicationException(
                        Response.Status.BAD_REQUEST.getStatusCode(),
                        "Trusted issuer file not found in ZIP: " + TRUSTED_ISSUER_FILE
                );
            }
        } catch (ApplicationException e) {
            throw e;
        } catch (Exception e) {
            log.error(ErrorResponse.ERROR_IN_POLICY_STORE.getDescription(), e);
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    "Error processing trusted issuers: " + e.getMessage()
            );
        }
    }

    /**
     * Validates issuer documents from central-directory entries and rejects archives whose central-directory
     * names or entry contents differ from the local-header scan.
     *
     * @param zipBytes        the policy-store archive bytes
     * @param localEntryNames entry names read from the local file headers
     * @param localEntryDigests SHA-256 digests of the local-header entry contents
     * @param expectedDomain   the configured Admin UI web-server host
     * @return whether the required Admin UI issuer file was found
     * @throws Exception if the archive cannot be read or validation fails
     */
    private boolean validateCentralDirectoryEntries(
            byte[] zipBytes,
            List<String> localEntryNames,
            List<byte[]> localEntryDigests,
            String expectedDomain)
            throws Exception {
        Path tempFile = createSecureTempFile("adminui-policy-store-check-", ".cjar");
        Path tempDirectory = tempFile.getParent();
        try {
            Files.write(tempFile, zipBytes);
            List<ZipEntry> entries = new ArrayList<>();
            List<String> centralEntryNames = new ArrayList<>();
            try (ZipFile zipFile = new ZipFile(tempFile.toFile())) {
                Enumeration<? extends ZipEntry> enumeration = zipFile.entries();
                while (enumeration.hasMoreElements()) {
                    ZipEntry entry = enumeration.nextElement();
                    entries.add(entry);
                    centralEntryNames.add(entry.getName());
                }

                boolean duplicates = new HashSet<>(centralEntryNames).size() != centralEntryNames.size();
                if (duplicates || !centralEntryNames.equals(localEntryNames)) {
                    throw new ApplicationException(
                            Response.Status.BAD_REQUEST.getStatusCode(),
                            "Inconsistent policy-store archive entries"
                    );
                }

                long totalUncompressed = 0;
                boolean adminUiIssuerFound = false;
                for (int i = 0; i < entries.size(); i++) {
                    EntryValidation result = validateCentralDirectoryEntry(zipFile, entries.get(i),
                            localEntryDigests.get(i), expectedDomain,
                            MAX_ARCHIVE_UNCOMPRESSED_SIZE - totalUncompressed);
                    totalUncompressed += result.consumedBytes;
                    adminUiIssuerFound |= result.adminUiIssuerFound;
                }
                return adminUiIssuerFound;
            }
        } finally {
            Files.deleteIfExists(tempFile);
            Files.deleteIfExists(tempDirectory);
        }
    }

    private EntryValidation validateCentralDirectoryEntry(ZipFile zipFile, ZipEntry entry,
            byte[] localDigest, String expectedDomain, long remaining) throws NoSuchAlgorithmException, IOException, ApplicationException, URISyntaxException  {
        String entryName = entry.getName();
        String normalizedName = entryName.toLowerCase(Locale.ROOT);
        boolean legacyIssuerFile = !entry.isDirectory()
                && normalizedName.startsWith(TRUSTED_ISSUERS_DIR)
                && normalizedName.endsWith(".json");
        boolean rootIssuersFile = !entry.isDirectory()
                && normalizedName.equals(TRUSTED_ISSUERS_ROOT_FILE);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long consumedBytes;
        boolean adminUiIssuerFound = false;
        try (InputStream input = zipFile.getInputStream(entry);
             InputStream digestedInput = new DigestInputStream(input, digest)) {
            if (!legacyIssuerFile && !rootIssuersFile) {
                consumedBytes = drainEntrySafely(digestedInput, remaining);
            } else {
                byte[] content = readEntryContentSafely(digestedInput, remaining);
                consumedBytes = content.length;
                validateIssuerDocument(content, rootIssuersFile, expectedDomain, entryName);
                adminUiIssuerFound = legacyIssuerFile && TRUSTED_ISSUER_FILE.equals(entryName);
            }
        }
        if (!MessageDigest.isEqual(localDigest, digest.digest())) {
            throw new ApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                    "Inconsistent policy-store archive entries");
        }
        return new EntryValidation(consumedBytes, adminUiIssuerFound);
    }

    private void validateIssuerDocument(byte[] content, boolean rootIssuersFile,
            String expectedDomain, String entryName) throws ApplicationException, URISyntaxException {
        JSONObject issuerDoc = new JSONObject(new String(content, StandardCharsets.UTF_8));
        if (rootIssuersFile) {
            validateTrustedIssuersRootFile(issuerDoc, expectedDomain, entryName);
            return;
        }
        String endpointField = issuerDoc.has("openid_configuration_endpoint")
                ? "openid_configuration_endpoint" : "configuration_endpoint";
        if (!issuerDoc.has(endpointField)) {
            throw new ApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                    "Missing 'openid_configuration_endpoint' or 'configuration_endpoint' in " + entryName);
        }
        validateIssuerEndpointHost(issuerDoc.getString(endpointField), expectedDomain, entryName);
    }

    private static final class EntryValidation {
        private final long consumedBytes;
        private final boolean adminUiIssuerFound;

        private EntryValidation(long consumedBytes, boolean adminUiIssuerFound) {
            this.consumedBytes = consumedBytes;
            this.adminUiIssuerFound = adminUiIssuerFound;
        }
    }

    /**
     * Synchronizes Admin UI role-to-scope mappings using the active Cedar policy store stored in the database.
     *
     * <p>The synchronization process includes:</p>
     * <ol>
     *     <li>Retrieving resource-to-scope mappings from persistence</li>
     *     <li>Fetching the active policy store from the database and parsing its Cedar archive (.cjar)</li>
     *     <li>Deriving principal-to-scope mappings from policies</li>
     *     <li>Generating Admin UI roles from the principals</li>
     *     <li>Generating role-permission mappings</li>
     *     <li>Removing duplicate permissions</li>
     *     <li>Updating Admin UI roles and permissions</li>
     * </ol>
     *
     * <p>This ensures that Admin UI access control remains consistent with
     * Cedar authorization policies.</p>
     *
     * @return {@link GenericResponse} indicating success or failure of the synchronization process
     * @throws ApplicationException if synchronization fails due to validation or system errors
     */

    public GenericResponse syncRoleScopeMapping() throws ApplicationException {
        try {
            // Retrieve all Admin UI resource-scope mappings from persistence
            final Filter filter = Filter.createPresenceFilter(AppConstants.ADMIN_UI_RESOURCE);
            List<AdminUIResourceScopesMapping> adminUIResourceScopesMappings =
                    entryManager.findEntries(AppConstants.ADMIN_UI_RESOURCE_SCOPES_MAPPING_DN,
                            AdminUIResourceScopesMapping.class, filter);

            // Convert resource-scope mappings to JSON safely
            JsonNode resourceScopesJson = CommonUtils.toJsonNode(adminUIResourceScopesMappings);

            // Validate inputs
            if (resourceScopesJson == null) {
                throw new ApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                        "Invalid input data for synchronization");
            }
            AdminUIPolicyStore activePolicyStore = getActivePolicyStore();
            if (activePolicyStore == null || (activePolicyStore.getBinaryPolicyStore() == null
                    && Strings.isNullOrEmpty(activePolicyStore.getPolicyStore()))) {
                log.error(ErrorResponse.NO_ACTIVE_POLICY_STORE_FOUND.getDescription());
                throw new ApplicationException(Response.Status.NOT_FOUND.getStatusCode(),
                        ErrorResponse.NO_ACTIVE_POLICY_STORE_FOUND.getDescription());
            }

            Map<String, Set<String>> principalsToScopesMap = mapPrincipalsToScopes(activePolicyStore, resourceScopesJson);

            // Validate mapping results
            if (principalsToScopesMap.isEmpty()) {
                log.warn("No role-to-scope mappings found during synchronization");
            }

            List<AdminRole> roles = createAdminRoles(principalsToScopesMap.keySet());
            List<RolePermissionMapping> rolePermissionMappings = createRolePermissionMappings(principalsToScopesMap);

            // Remove duplicate permissions efficiently
            List<RolePermissionMapping> updatedMappings = removeDuplicatePermissions(rolePermissionMappings);

            // Derived scopes come only from the stored resource-scope mappings, which may extend the permission catalog.
            Set<String> resourceScopes = adminUIResourceScopesMappings.stream()
                    .map(AdminUIResourceScopesMapping::getScopes).filter(Objects::nonNull)
                    .flatMap(List::stream).collect(Collectors.toSet());

            // Update services
            adminUIService.resetRoles(roles);
            adminUIService.resetPermissionsToRoleFromPolicySync(updatedMappings, resourceScopes);

            return CommonUtils.createGenericResponse(true, 200,
                    "Sync of role-to-scope mappings from the policy store completed successfully.");

        } catch (ApplicationException e) {
            throw e; // Re-throw ApplicationException as is
        } catch (Exception e) {
            log.error(ErrorResponse.SYNC_ROLE_SCOPES_MAPPING_ERROR.getDescription(), e);
            throw new ApplicationException(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode(),
                    ErrorResponse.SYNC_ROLE_SCOPES_MAPPING_ERROR.getDescription());
        }
    }

    /**
     * Retrieves the single active policy-store from persistence.
     *
     * @return the active {@link AdminUIPolicyStore}, or {@code null} if none is active
     */
    private AdminUIPolicyStore getActivePolicyStore() {
        Filter activeFilter = Filter.createEqualityFilter(AppConstants.STATUS, AppConstants.STATUS_ACTIVE);
        List<AdminUIPolicyStore> activeStores =
                entryManager.findEntries(POLICY_STORE_DN, AdminUIPolicyStore.class, activeFilter);

        if (CollectionUtils.isEmpty(activeStores)) {
            return null;
        }
        if (activeStores.size() > 1) {
            log.warn("Found {} active policy-stores; using the first one.", activeStores.size());
        }
        return activeStores.get(0);
    }

    /**
     * Creates a temp .cjar file inside a dedicated private temp directory so it is not placed
     * in a world-writable public temp location.
     *
     * @param prefix the filename prefix to use
     * @param suffix the filename suffix to use
     * @return a unique temp file in a restricted directory
     * @throws IOException if the temp file cannot be created
     */
    private static Path createSecureTempFile(String prefix, String suffix) throws IOException {
        Path tempDirectory = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), prefix);
        try {
            if (Files.getFileAttributeView(tempDirectory, java.nio.file.attribute.PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(tempDirectory, PosixFilePermissions.fromString("rwx------"));
            }
        } catch (UnsupportedOperationException ignored) {
            // Some file systems do not support POSIX permissions; the temp directory is still unique.
        }
        return Files.createTempFile(tempDirectory, prefix, suffix);
    }

    /**
     * Writes the policy-store document to a temporary .cjar archive and derives
     * principal-to-scope mappings from it. The temporary file is always removed afterwards.
     *
     * @param policyStore        the active policy-store whose document should be parsed
     * @param resourceScopesJson the resource-to-scope mappings used during parsing
     * @return principal-to-scope mappings derived from the policy-store
     * @throws ApplicationException if the document cannot be decoded or parsed
     */
    private Map<String, Set<String>> mapPrincipalsToScopes(AdminUIPolicyStore policyStore, JsonNode resourceScopesJson)
            throws ApplicationException {
        Path tempFile = null;
        Path tempDirectory = null;
        try {
            byte[] zipBytes = policyStore.getBinaryPolicyStore();
            if (zipBytes == null) {
                zipBytes = Base64.getDecoder().decode(policyStore.getPolicyStore());
            }
            tempFile = createSecureTempFile("adminui-policy-store-", ".cjar");
            tempDirectory = tempFile.getParent();
            Files.write(tempFile, zipBytes);

            try (ZipFile zipFile = new ZipFile(tempFile.toFile())) {
                return policyToScopeMapper.processZipFile(zipFile, resourceScopesJson);
            }
        } catch (Exception e) {
            log.error(ErrorResponse.ERROR_IN_POLICY_STORE.getDescription(), e);
            throw new ApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.ERROR_IN_POLICY_STORE.getDescription());
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException e) {
                    log.warn("Failed to delete temporary policy-store file: {}", tempFile, e);
                }
            }
            if (tempDirectory != null) {
                try {
                    Files.deleteIfExists(tempDirectory);
                } catch (IOException e) {
                    log.warn("Failed to delete temporary policy-store directory: {}", tempDirectory, e);
                }
            }
        }
    }

    /**
     * Extracted method for creating AdminRole objects
     */
    private List<AdminRole> createAdminRoles(Set<String> roleNames) {
        return roleNames.stream()
                .map(roleName -> {
                    AdminRole role = new AdminRole();
                    role.setRole(roleName);
                    role.setDescription("Role created after parsing policy-store for " + roleName);
                    role.setDeletable(true);
                    return role;
                })
                .collect(Collectors.toList());
    }

    /**
     * Extracted method for creating RolePermissionMapping objects
     */
    private List<RolePermissionMapping> createRolePermissionMappings(Map<String, Set<String>> principalsToScopesMap) {
        return principalsToScopesMap.entrySet().stream()
                .map(entry -> {
                    RolePermissionMapping rpm = new RolePermissionMapping();
                    rpm.setRole(entry.getKey());
                    rpm.setPermissions(new ArrayList<>(entry.getValue()));
                    return rpm;
                })
                .collect(Collectors.toList());
    }

    /**
     * Create a new list of role-to-permission mappings where duplicate permissions for each role are removed while preserving their original order.
     *
     * @param rolePermissionMappings the list of role-to-permission mappings to process; each mapping's permissions may contain duplicates
     * @return a new list of RolePermissionMapping with duplicates removed from each mapping's permissions (iteration order preserved)
     */
    private List<RolePermissionMapping> removeDuplicatePermissions(List<RolePermissionMapping> rolePermissionMappings) {
        return rolePermissionMappings.stream()
                .map(entry -> {
                    RolePermissionMapping rpm = new RolePermissionMapping();
                    rpm.setRole(entry.getRole());
                    // Use LinkedHashSet to maintain order while removing duplicates
                    rpm.setPermissions(new ArrayList<>(new LinkedHashSet<>(entry.getPermissions())));
                    return rpm;
                })
                .collect(Collectors.toList());
    }

    /**
     * Builds the persistence DN for a policy store from its inum.
     *
     * @param inum the policy store inum
     * @return the fully-qualified DN under the policy-store base DN
     */
    public String getDnForPolicyStore(String inum) {
        return String.format("inum=%s,%s", inum, POLICY_STORE_DN);
    }

    private void validateTrustedIssuersRootFile(JSONObject issuersDoc, String expectedDomain, String entryName)
            throws ApplicationException, URISyntaxException {
        for (String tokenType : issuersDoc.keySet()) {
            JSONObject tokenConfig = issuersDoc.optJSONObject(tokenType);
            JSONObject endpoints = tokenConfig == null ? null : tokenConfig.optJSONObject("configuration_endpoints");
            if (endpoints == null) {
                continue;
            }
            for (String field : new String[]{"configuration", "jwks"}) {
                if (endpoints.has(field)) {
                    validateIssuerEndpointHost(endpoints.optString(field, null), expectedDomain, entryName);
                }
            }
        }
    }

    private void validateIssuerEndpointHost(String endpoint, String expectedDomain, String entryName)
            throws ApplicationException, URISyntaxException {
        String issuerDomain = endpoint == null ? null : new URI(endpoint).getHost();
        if (issuerDomain == null || !issuerDomain.equalsIgnoreCase(expectedDomain)) {
            if(log.isErrorEnabled()) {
                log.error("Trusted issuer endpoint host does not match Admin UI host: {}", escapeLog(entryName));
            }
            throw new ApplicationException(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    ErrorResponse.POLICY_STORE_DOMAIN_NOT_MATCHING.getDescription()
            );
        }
    }

    private long drainEntrySafely(InputStream is, long remainingBudget) throws IOException {
        return drainEntrySafely(is, remainingBudget, null);
    }

    private long drainEntrySafely(InputStream is, long remainingBudget, MessageDigest digest) throws IOException {
        byte[] buffer = new byte[4096];
        long totalRead = 0;
        int len;
        while ((len = is.read(buffer)) != -1) {
            totalRead += len;
            if (totalRead > remainingBudget) {
                throw new IOException("ZIP archive too large when decompressed");
            }
            if (digest != null) {
                digest.update(buffer, 0, len);
            }
        }
        return totalRead;
    }

    /**
     * Reads a zip entry's bytes while enforcing per-entry and archive decompressed-size limits.
     *
     * @param is the input stream positioned at the entry to read
     * @param remainingArchiveBudget the remaining decompressed archive size allowed
     * @return the entry content bytes
     * @throws IOException if reading fails or either size limit is exceeded
     */
    private byte[] readEntryContentSafely(InputStream is, long remainingArchiveBudget) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int len;
        long totalRead = 0;

        while ((len = is.read(buffer)) != -1) {
            totalRead += len;
            if (totalRead > MAX_ENTRY_SIZE) {
                throw new IOException("ZIP entry too large (possible ZIP bomb greater than 3 MB)");
            }
            if (totalRead > remainingArchiveBudget) {
                throw new IOException("ZIP archive too large when decompressed");
            }
            baos.write(buffer, 0, len);
        }
        return baos.toByteArray();
    }

    /**
     * Returns the maximum number of records a search may return.
     *
     * @return the configured API max count if positive, otherwise {@link ApiConstants#DEFAULT_MAX_COUNT}
     */
    public int getRecordMaxCount() {
        log.trace(" MaxCount details - ApiAppConfiguration.MaxCount():{}, DEFAULT_MAX_COUNT:{} ",
                configurationFactory.getApiAppConfiguration().getMaxCount(), ApiConstants.DEFAULT_MAX_COUNT);
        return (configurationFactory.getApiAppConfiguration().getMaxCount() > 0
                ? configurationFactory.getApiAppConfiguration().getMaxCount()
                : ApiConstants.DEFAULT_MAX_COUNT);
    }
}
