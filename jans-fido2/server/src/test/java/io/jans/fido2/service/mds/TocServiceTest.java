/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service.mds;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sun.net.httpserver.HttpServer;
import io.jans.fido2.exception.Fido2RuntimeException;
import io.jans.fido2.exception.mds.MdsRateLimitedException;
import io.jans.fido2.model.conf.AppConfiguration;
import io.jans.fido2.model.conf.Fido2Configuration;
import io.jans.fido2.model.conf.MetadataServer;
import io.jans.fido2.service.CertificateService;
import io.jans.service.document.store.model.Document;
import io.jans.service.document.store.service.DBDocumentService;
import io.jans.util.Pair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TocServiceTest {

    @Spy
    @InjectMocks
    private TocService tocService;

    @Mock
    private Logger log;
    @Mock
    private AppConfiguration appConfiguration;
    @Mock
    private DBDocumentService dbDocumentService;
    @Mock
    private CertificateService certificateService;

    private static final String TOC_FOLDER = "/etc/jans/conf/fido2/mds/toc";

    private Fido2Configuration configuration(boolean disabled, int retries) {
        Fido2Configuration cfg = new Fido2Configuration();
        cfg.setDisableMetadataService(disabled);
        cfg.setMdsDownloadStartupRetries(retries);
        cfg.setMdsDownloadStartupRetryInterval(0);
        cfg.setMdsTocsFolder(TOC_FOLDER);
        return cfg;
    }

    private void configureMetadataServers(List<MetadataServer> servers) {
        Fido2Configuration cfg = mock(Fido2Configuration.class);
        when(cfg.getMetadataServers()).thenReturn(servers);
        when(appConfiguration.getFido2Configuration()).thenReturn(cfg);
    }

    // ---- fetchMetadata(boolean) retry control flow ----

    @Test
    void fetchMetadata_metadataServiceDisabled_doesNothing() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(true, 3));

        tocService.fetchMetadata(true);

        verify(tocService, never()).fetchMetadataOnce();
        verify(tocService, never()).isTocContentMissing();
    }

    @Test
    void fetchMetadata_notStartup_singleAttemptNoRetry() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        doReturn(TocService.TocDownloadOutcome.FAILED).when(tocService).fetchMetadataOnce();

        // retryWhenTocMissing = false => stale-TOC path: exactly one attempt, no missing-check, no retry.
        tocService.fetchMetadata(false);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).isTocContentMissing();
        verify(tocService, never()).sleepBeforeRetry();
    }

    @Test
    void fetchMetadata_startupTocPresent_singleAttempt() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        doReturn(false).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.FAILED).when(tocService).fetchMetadataOnce();

        // TOC present but possibly stale: a single attempt, matching the daily timer behaviour.
        tocService.fetchMetadata(true);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).sleepBeforeRetry();
    }

    @Test
    void fetchMetadata_startupTocMissingAllFail_retriesConfiguredTimes() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        doReturn(true).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.FAILED).when(tocService).fetchMetadataOnce();
        doNothing().when(tocService).sleepBeforeRetry();

        tocService.fetchMetadata(true);

        // The property counts retries, so 3 => one initial attempt plus 3 retries, with a wait between
        // each (i.e. attempts - 1 sleeps).
        verify(tocService, times(4)).fetchMetadataOnce();
        verify(tocService, times(3)).sleepBeforeRetry();
    }

    @Test
    void fetchMetadata_startupZeroRetries_singleAttempt() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 0));
        doReturn(true).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.FAILED).when(tocService).fetchMetadataOnce();

        // Zero retries still performs the initial attempt.
        tocService.fetchMetadata(true);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).sleepBeforeRetry();
    }

    @Test
    void fetchMetadata_startupNegativeRetries_singleAttempt() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, -5));
        doReturn(true).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.FAILED).when(tocService).fetchMetadataOnce();

        // A misconfigured (negative) retry count must not disable the download altogether.
        tocService.fetchMetadata(true);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).sleepBeforeRetry();
    }

    @Test
    void fetchMetadata_startupTocRecoversAfterFirstAttempt_stopsEarly() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        // First check computes maxAttempts (missing); after the first attempt the TOC is present.
        doReturn(true, false).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.FAILED).when(tocService).fetchMetadataOnce();
        doNothing().when(tocService).sleepBeforeRetry();

        tocService.fetchMetadata(true);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).sleepBeforeRetry();
    }

    @Test
    void fetchMetadata_startupDownloadSucceeds_stopsAfterFirstAttempt() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        doReturn(true).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.PUBLISHED).when(tocService).fetchMetadataOnce();

        tocService.fetchMetadata(true);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).sleepBeforeRetry();
    }

    /**
     * HTTP 429 is the endpoint explicitly asking us to back off. Retrying it immediately would hammer a
     * service that is already throttling us, so the missing-TOC retry loop must stop on that outcome.
     */
    @Test
    void fetchMetadata_startupRateLimited_doesNotRetry() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        doReturn(true).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.RATE_LIMITED).when(tocService).fetchMetadataOnce();

        tocService.fetchMetadata(true);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).sleepBeforeRetry();
    }

    /**
     * A cached TOC that is still current means no download was attempted at all; there is nothing to
     * retry in that case either.
     */
    @Test
    void fetchMetadata_startupDownloadSkipped_doesNotRetry() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        doReturn(true).when(tocService).isTocContentMissing();
        doReturn(TocService.TocDownloadOutcome.SKIPPED).when(tocService).fetchMetadataOnce();

        tocService.fetchMetadata(true);

        verify(tocService, times(1)).fetchMetadataOnce();
        verify(tocService, never()).sleepBeforeRetry();
    }

    // ---- isTocContentMissing() ----

    @Test
    void isTocContentMissing_noDocuments_returnsTrue() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        when(dbDocumentService.getDocumentsByFilePath(TOC_FOLDER)).thenReturn(Collections.emptyList());

        assertTrue(tocService.isTocContentMissing());
    }

    @Test
    void isTocContentMissing_emptyContent_returnsTrue() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        Document document = new Document();
        document.setDocument("");
        when(dbDocumentService.getDocumentsByFilePath(TOC_FOLDER)).thenReturn(Collections.singletonList(document));

        assertTrue(tocService.isTocContentMissing());
    }

    @Test
    void isTocContentMissing_withContent_returnsFalse() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        Document document = new Document();
        document.setDocument("some-base64-encoded-toc-blob");
        when(dbDocumentService.getDocumentsByFilePath(TOC_FOLDER))
                .thenReturn(Arrays.asList(document, new Document()));

        assertFalse(tocService.isTocContentMissing());
    }

    @Test
    void isTocContentMissing_withBinaryContent_returnsFalse() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        Document document = new Document();
        document.setBinaryDocument(new byte[] { 1 });
        when(dbDocumentService.getDocumentsByFilePath(TOC_FOLDER)).thenReturn(Collections.singletonList(document));

        assertFalse(tocService.isTocContentMissing());
    }

    @Test
    void isTocContentMissing_lookupThrows_treatedAsMissing() {
        when(appConfiguration.getFido2Configuration()).thenReturn(configuration(false, 3));
        when(dbDocumentService.getDocumentsByFilePath(any())).thenThrow(new RuntimeException("DB down"));

        // A failure to determine the state must be conservative: assume missing so retries kick in.
        assertTrue(tocService.isTocContentMissing());
    }

    // ---- addConfiguredMetadataServerRootCerts() ----

    @Test
    void addConfiguredMetadataServerRootCerts_ifRootCertSet_addsTrustAnchor() {
        MetadataServer server = new MetadataServer();
        server.setRootCert("BASE64-DER-CERT");
        configureMetadataServers(Collections.singletonList(server));
        X509Certificate cert = mock(X509Certificate.class);
        when(certificateService.getCertificate("BASE64-DER-CERT")).thenReturn(cert);

        List<X509Certificate> trusted = new ArrayList<>();
        tocService.addConfiguredMetadataServerRootCerts(trusted);

        assertEquals(1, trusted.size());
        assertTrue(trusted.contains(cert));
    }

    @Test
    void addConfiguredMetadataServerRootCerts_ifRootCertEmpty_noChange() {
        MetadataServer server = new MetadataServer();
        server.setRootCert("");
        configureMetadataServers(Collections.singletonList(server));

        List<X509Certificate> trusted = new ArrayList<>();
        tocService.addConfiguredMetadataServerRootCerts(trusted);

        assertTrue(trusted.isEmpty());
    }

    @Test
    void addConfiguredMetadataServerRootCerts_ifNoMetadataServers_noChange() {
        configureMetadataServers(Collections.emptyList());

        List<X509Certificate> trusted = new ArrayList<>();
        tocService.addConfiguredMetadataServerRootCerts(trusted);

        assertTrue(trusted.isEmpty());
    }

    @Test
    void addConfiguredMetadataServerRootCerts_ifMetadataServersNull_noChange() {
        configureMetadataServers(null);

        List<X509Certificate> trusted = new ArrayList<>();
        tocService.addConfiguredMetadataServerRootCerts(trusted);

        assertTrue(trusted.isEmpty());
    }

    @Test
    void addConfiguredMetadataServerRootCerts_ifCertificateNull_noChange() {
        MetadataServer server = new MetadataServer();
        server.setRootCert("BASE64-DER-CERT");
        configureMetadataServers(Collections.singletonList(server));
        when(certificateService.getCertificate("BASE64-DER-CERT")).thenReturn(null);

        List<X509Certificate> trusted = new ArrayList<>();
        tocService.addConfiguredMetadataServerRootCerts(trusted);

        assertTrue(trusted.isEmpty());
    }

    @Test
    void addConfiguredMetadataServerRootCerts_ifRootCertMalformed_skipsWithoutThrowing() {
        MetadataServer server = new MetadataServer();
        server.setRootCert("BAD-CERT");
        configureMetadataServers(Collections.singletonList(server));
        when(certificateService.getCertificate(anyString())).thenThrow(new RuntimeException("bad cert"));

        List<X509Certificate> trusted = new ArrayList<>();
        // Must not propagate — a malformed rootCert falls back to the folder-based trust.
        tocService.addConfiguredMetadataServerRootCerts(trusted);

        assertTrue(trusted.isEmpty());
    }

    // --- Retry-After parsing -------------------------------------------------------------------

    @Test
    void parseRetryAfterSeconds_ifDeltaSeconds_returnsValue() {
        assertEquals(120, tocService.parseRetryAfterSeconds("120"));
        assertEquals(0, tocService.parseRetryAfterSeconds(" 0 "));
    }

    @Test
    void parseRetryAfterSeconds_ifHttpDate_returnsPositiveDelay() {
        String httpDate = ZonedDateTime.now(ZoneOffset.UTC).plusMinutes(5)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);

        Integer seconds = tocService.parseRetryAfterSeconds(httpDate);

        assertNotNull(seconds);
        // Allow for clock granularity between formatting and parsing.
        assertTrue(seconds > 280 && seconds <= 300, "unexpected delay: " + seconds);
    }

    @Test
    void parseRetryAfterSeconds_ifHttpDateInThePast_returnsZero() {
        String httpDate = ZonedDateTime.now(ZoneOffset.UTC).minusMinutes(5)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);

        assertEquals(0, tocService.parseRetryAfterSeconds(httpDate));
    }

    @Test
    void parseRetryAfterSeconds_ifAbsentOrUnparseable_returnsNull() {
        assertNull(tocService.parseRetryAfterSeconds(null));
        assertNull(tocService.parseRetryAfterSeconds(""));
        assertNull(tocService.parseRetryAfterSeconds("not-a-delay"));
    }

    @Test
    void parseRetryAfterSeconds_ifNegativeDeltaSeconds_clampsToZero() {
        assertEquals(0, tocService.parseRetryAfterSeconds("-30"));
    }

    // --- TOC download over HTTP ----------------------------------------------------------------

    /**
     * Starts a loopback HTTP server that replies with the given status, recording the User-Agent it
     * received. Uses the JDK's own HttpServer so no HTTP-mocking dependency is needed.
     */
    private HttpServer startStubMds(int status, String retryAfter, String body,
                                    AtomicReference<String> observedUserAgent) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            observedUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
            if (retryAfter != null) {
                exchange.getResponseHeaders().add("Retry-After", retryAfter);
            }
            byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
            if (payload.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            }
            exchange.close();
        });
        server.start();
        return server;
    }

    private URL urlOf(HttpServer server) throws IOException {
        return URI.create(
                "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/").toURL();
    }

    @Test
    void downloadMdsFromServer_ifRateLimited_throwsMdsRateLimitedExceptionWithRetryAfter() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(429, "300", null, userAgent);
        try {
            URL metadataUrl = urlOf(server);
            MdsRateLimitedException ex = assertThrows(MdsRateLimitedException.class,
                    () -> tocService.downloadMdsFromServer(metadataUrl));

            assertEquals(300, ex.getRetryAfterSeconds());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadMdsFromServer_ifRateLimitedWithoutRetryAfter_retryAfterIsNull() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(429, null, null, userAgent);
        try {
            URL metadataUrl = urlOf(server);
            MdsRateLimitedException ex = assertThrows(MdsRateLimitedException.class,
                    () -> tocService.downloadMdsFromServer(metadataUrl));

            assertNull(ex.getRetryAfterSeconds());
        } finally {
            server.stop(0);
        }
    }

    /**
     * A 429 must be distinguishable from other failures so a retry loop can back off instead of
     * hammering the endpoint; other error statuses stay generic.
     */
    @Test
    void downloadMdsFromServer_ifServerError_throwsGenericFailureNotRateLimited() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(503, null, null, userAgent);
        try {
            URL metadataUrl = urlOf(server);
            Fido2RuntimeException ex = assertThrows(Fido2RuntimeException.class,
                    () -> tocService.downloadMdsFromServer(metadataUrl));

            assertTrue(ex.getMessage().contains("503"), "expected the status in the message: " + ex.getMessage());
            assertFalse(ex instanceof MdsRateLimitedException, "503 must not be reported as rate limiting");
        } finally {
            server.stop(0);
        }
    }

    /**
     * The JDK default "Java/<version>" User-Agent is what the FIDO Alliance CDN throttles, so pin
     * that we identify ourselves instead.
     */
    @Test
    void downloadMdsFromServer_sendsIdentifyingUserAgent() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(200, null, "toc-blob", userAgent);
        try {
            Fido2Configuration cfg = mock(Fido2Configuration.class);
            when(cfg.getMdsTocsFolder()).thenReturn("/etc/jans/conf/fido2/mds/toc");
            when(appConfiguration.getFido2Configuration()).thenReturn(cfg);
            when(dbDocumentService.getDocumentsByFilePath(anyString()))
                    .thenReturn(Collections.singletonList(new Document()));

            // The stub body is not a signed TOC, so the download is rejected before it is stored — the
            // request itself still went out, which is what this test pins.
            URL metadataUrl = urlOf(server);
            assertThrows(Fido2RuntimeException.class, () -> tocService.downloadMdsFromServer(metadataUrl));

            assertEquals("Janssen-FIDO2", userAgent.get());
        } finally {
            server.stop(0);
        }
    }

    /**
     * A malformed HTTP 200 must not replace the cached TOC. The stored blob is the only copy, so
     * persisting first and validating afterwards would leave the server with no usable metadata after
     * a single bad response from the endpoint.
     */
    @Test
    void downloadMdsFromServer_ifDownloadedTocIsMalformed_doesNotReplaceTheCachedBlob() throws Exception {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(200, null, "not-a-signed-toc", userAgent);
        try {
            Fido2Configuration cfg = mock(Fido2Configuration.class);
            when(cfg.getMdsTocsFolder()).thenReturn(TOC_FOLDER);
            when(cfg.getMdsCertsFolder()).thenReturn("/etc/jans/conf/fido2/mds/cert");
            when(appConfiguration.getFido2Configuration()).thenReturn(cfg);
            when(dbDocumentService.getDocumentsByFilePath(anyString()))
                    .thenReturn(Collections.singletonList(new Document()));

            URL metadataUrl = urlOf(server);
            assertThrows(Fido2RuntimeException.class, () -> tocService.downloadMdsFromServer(metadataUrl));

            verify(dbDocumentService, never()).updateDocument(any());
        } finally {
            server.stop(0);
        }
    }

    /**
     * The counterpart at the refresh level: a bad download must not be reported as a successful
     * refresh, and must not stamp lastSuccessfulRefresh.
     */
    @Test
    void fetchMetadata_ifDownloadedTocIsMalformed_isNotRecordedAsSuccessful() throws Exception {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(200, null, "not-a-signed-toc", userAgent);
        try {
            String staleMarker = LocalDate.now().minusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE);
            configureForFallback(staleMarker, urlOf(server).toString());

            tocService.fetchMetadata();

            assertNull(tocService.getLastSuccessfulRefresh(), "a malformed TOC is not a successful refresh");
            assertNotNull(tocService.getLastRefreshError());
            verify(dbDocumentService, never()).updateDocument(any());
        } finally {
            server.stop(0);
        }
    }

    // --- Expiry gate on the cached TOC ---------------------------------------------------------

    private Pair<LocalDate, Map<String, JsonNode>> parsedToc(LocalDate nextUpdate) {
        Map<String, JsonNode> entries = new HashMap<>();
        entries.put("aaguid-1", JsonNodeFactory.instance.objectNode());
        return new Pair<>(nextUpdate, entries);
    }

    /**
     * The fail-closed guarantee: when falling back to the cached blob, a TOC past its own nextUpdate
     * is discarded so enforced attestation keeps rejecting rather than validating against stale
     * metadata.
     */
    @Test
    void acceptParsedToc_ifExpiredAndRejectExpired_returnsEmpty() {
        Map<String, JsonNode> accepted =
                tocService.acceptParsedToc(parsedToc(LocalDate.now().minusDays(1)), true);

        assertTrue(accepted.isEmpty(), "an expired cached TOC must not be published");
    }

    @Test
    void acceptParsedToc_ifUnexpiredAndRejectExpired_returnsEntries() {
        Map<String, JsonNode> accepted =
                tocService.acceptParsedToc(parsedToc(LocalDate.now().plusDays(1)), true);

        assertEquals(1, accepted.size());
        assertTrue(accepted.containsKey("aaguid-1"));
    }

    /**
     * A TOC expiring today is still inside its validity window.
     */
    @Test
    void acceptParsedToc_ifExpiringToday_returnsEntries() {
        Map<String, JsonNode> accepted = tocService.acceptParsedToc(parsedToc(LocalDate.now()), true);

        assertEquals(1, accepted.size());
    }

    /**
     * A freshly downloaded TOC is used as-is — the expiry gate only guards the cached-fallback path.
     */
    @Test
    void acceptParsedToc_ifExpiredButNotRejectingExpired_returnsEntries() {
        Map<String, JsonNode> accepted =
                tocService.acceptParsedToc(parsedToc(LocalDate.now().minusDays(1)), false);

        assertEquals(1, accepted.size());
    }

    @Test
    void acceptParsedToc_ifNextUpdateUnknown_returnsEntries() {
        Map<String, JsonNode> accepted = tocService.acceptParsedToc(parsedToc(null), true);

        assertEquals(1, accepted.size());
    }

    // --- Cached TOC fallback -------------------------------------------------------------------

    /**
     * Builds a TOC document whose stored nextUpdate marker is {@code daysFromNow} away, and points the
     * metadata server at a stub that fails the download.
     */
    private Fido2Configuration configureForFallback(String storedNextUpdate, String metadataUrl) {
        Fido2Configuration cfg = mock(Fido2Configuration.class);
        when(cfg.isDisableMetadataService()).thenReturn(false);
        when(cfg.getMdsTocsFolder()).thenReturn("/etc/jans/conf/fido2/mds/toc");
        when(cfg.getMdsCertsFolder()).thenReturn("/etc/jans/conf/fido2/mds/cert");
        MetadataServer metadataServer = new MetadataServer();
        metadataServer.setUrl(metadataUrl);
        when(cfg.getMetadataServers()).thenReturn(Collections.singletonList(metadataServer));
        when(appConfiguration.getFido2Configuration()).thenReturn(cfg);

        Document tocDocument = new Document();
        tocDocument.setDescription(storedNextUpdate);
        tocDocument.setDocument("CACHED-BLOB");
        when(dbDocumentService.getDocumentsByFilePath(anyString()))
                .thenReturn(Collections.singletonList(tocDocument));
        return cfg;
    }

    /**
     * The client-reported failure: MDS answers 429 at startup. The download must not propagate out of
     * the CDI observer, and the server must fall back to the TOC already cached in the DB instead of
     * coming up with no metadata at all.
     */
    @Test
    void fetchMetadata_ifDownloadRateLimited_doesNotPropagateAndFallsBackToCache() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(429, "300", null, userAgent);
        try {
            String staleMarker = LocalDate.now().minusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE);
            configureForFallback(staleMarker, urlOf(server).toString());

            // A 429 at startup previously escaped the ApplicationInitialized observer.
            assertDoesNotThrow(() -> tocService.fetchMetadata());

            // The download was attempted (and throttled), then the cache path ran instead of the
            // exception propagating.
            assertEquals("Janssen-FIDO2", userAgent.get(), "the download should have been attempted");
        } finally {
            server.stop(0);
        }
    }

    /**
     * When the cached TOC is still current no download is attempted, and the cache path runs instead.
     * Previously refreshTOCEntries() only ran after a successful download, so a restart inside the
     * validity window left the entry map null. Asserting the entries are actually published needs a
     * real signed TOC blob, which belongs in an integration test rather than here.
     */
    @Test
    void fetchMetadata_ifCachedTocStillCurrent_doesNotDownload() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(500, null, null, userAgent);
        try {
            String futureMarker = LocalDate.now().plusDays(20).format(DateTimeFormatter.ISO_LOCAL_DATE);
            configureForFallback(futureMarker, urlOf(server).toString());

            tocService.fetchMetadata();

            // No request may be issued while the cached TOC is still inside its validity window.
            assertNull(userAgent.get(), "a download was attempted despite a current cached TOC");
        } finally {
            server.stop(0);
        }
    }

    /**
     * A fresh install whose TOC document row is missing must still start: reading the update date
     * throws DocumentException, which previously escaped the ApplicationInitialized observer.
     */
    @Test
    void fetchMetadata_ifTocDocumentMissing_doesNotPropagate() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(429, null, null, userAgent);
        try {
            configureForFallback(LocalDate.now().toString(), urlOf(server).toString());
            when(dbDocumentService.getDocumentsByFilePath(anyString())).thenReturn(Collections.emptyList());

            assertDoesNotThrow(() -> tocService.fetchMetadata());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchMetadata_ifMetadataServiceDisabled_doesNothing() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(200, null, "toc-blob", userAgent);
        try {
            Fido2Configuration cfg = mock(Fido2Configuration.class);
            when(cfg.isDisableMetadataService()).thenReturn(true);
            when(appConfiguration.getFido2Configuration()).thenReturn(cfg);

            tocService.fetchMetadata();

            assertNull(userAgent.get(), "no download may happen when the metadata service is disabled");
        } finally {
            server.stop(0);
        }
    }

    // --- Refresh diagnostics retained for the MDS health endpoint (#14639) ----------------------

    /**
     * Before a refresh has run there is nothing to report, and in particular no entries — the state a
     * health endpoint has to render as DOWN rather than blowing up.
     */
    @Test
    void refreshDiagnostics_beforeAnyRefresh_areEmpty() {
        assertEquals(0, tocService.getTocEntryCount());
        assertNull(tocService.getLoadedTocNextUpdate());
        assertNull(tocService.getLastSuccessfulRefresh());
        assertNull(tocService.getLastRefreshError());
    }

    /**
     * The failure that used to be written to the log and then discarded is now retained. A download
     * that never succeeded must not leave a lastSuccessfulRefresh behind.
     */
    @Test
    void fetchMetadata_ifDownloadFails_retainsTheReasonAndStampsNoSuccess() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(500, null, null, userAgent);
        try {
            String staleMarker = LocalDate.now().minusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE);
            configureForFallback(staleMarker, urlOf(server).toString());

            tocService.fetchMetadata();

            assertNotNull(tocService.getLastRefreshError(), "the refresh failure must be retained");
            assertTrue(tocService.getLastRefreshError().contains("500"),
                    "expected the upstream status in the reason: " + tocService.getLastRefreshError());
            assertNull(tocService.getLastSuccessfulRefresh(), "no refresh succeeded");
        } finally {
            server.stop(0);
        }
    }

    /**
     * The root cause has to survive the cached-blob fallback. That fallback re-parses the very blob the
     * failed download was meant to replace, so it usually fails too; if the later failure won, an
     * unreachable endpoint would be reported as an unparseable document.
     */
    @Test
    void fetchMetadata_ifRateLimited_reportsRateLimitingNotTheFallbackParseFailure() throws IOException {
        AtomicReference<String> userAgent = new AtomicReference<>();
        HttpServer server = startStubMds(429, "300", null, userAgent);
        try {
            String staleMarker = LocalDate.now().minusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE);
            configureForFallback(staleMarker, urlOf(server).toString());

            tocService.fetchMetadata();

            String reason = tocService.getLastRefreshError();
            assertNotNull(reason);
            assertTrue(reason.contains("rate-limited"), "expected the rate-limit reason, got: " + reason);
            assertTrue(reason.contains("300"), "expected the Retry-After hint, got: " + reason);
        } finally {
            server.stop(0);
        }
    }

    /**
     * Reading the entry count must tolerate the window before the first refresh publishes a map, since
     * the health endpoint can be called at any point during startup.
     */
    @Test
    void getTocEntryCount_ifMetadataServiceDisabled_isZeroAfterRefresh() {
        Fido2Configuration cfg = mock(Fido2Configuration.class);
        when(cfg.isDisableMetadataService()).thenReturn(true);
        when(appConfiguration.getFido2Configuration()).thenReturn(cfg);

        tocService.refreshTOCEntries();

        assertEquals(0, tocService.getTocEntryCount());
    }
}
