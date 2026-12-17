package io.jans.fido2.service.operation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jans.fido2.model.assertion.AssertionOptionsGenerate;
import io.jans.fido2.model.assertion.AssertionResult;
import io.jans.fido2.model.audit.LockAuditEvent;
import io.jans.fido2.model.conf.AppConfiguration;
import io.jans.fido2.model.conf.Fido2Configuration;
import io.jans.fido2.model.error.ErrorResponseFactory;
import io.jans.fido2.model.error.Fido2ErrorResponse;
import io.jans.fido2.exception.Fido2NativeFailureException;
import io.jans.fido2.model.telemetry.NativeClientTelemetry;
import io.jans.fido2.exception.Fido2RuntimeException;
import io.jans.fido2.model.trust.NativeFailureDiagnostic;
import io.jans.fido2.service.ChallengeGenerator;
import io.jans.fido2.service.audit.LockAuditEventCollector;
import io.jans.fido2.service.audit.trace.TraceEmitter;
import io.jans.fido2.service.persist.UserSessionIdService;
import io.jans.fido2.service.audit.trace.TraceRecordBuilder;
import io.jans.fido2.service.external.ExternalFido2Service;
import io.jans.fido2.service.persist.AuthenticationPersistenceService;
import io.jans.fido2.service.persist.RegistrationPersistenceService;
import io.jans.fido2.service.shared.MetricService;
import io.jans.fido2.service.util.CommonUtilService;
import io.jans.fido2.service.verifier.AssertionVerifier;
import io.jans.fido2.service.verifier.CommonVerifiers;
import io.jans.fido2.service.verifier.DomainVerifier;
import io.jans.orm.model.fido2.Fido2AuthenticationData;
import io.jans.orm.model.fido2.Fido2AuthenticationEntry;
import io.jans.orm.model.fido2.Fido2AuthenticationStatus;
import io.jans.orm.model.fido2.UserVerification;
import io.jans.orm.model.fido2.Fido2RegistrationData;
import io.jans.orm.model.fido2.Fido2RegistrationEntry;
import io.jans.orm.model.fido2.Fido2RegistrationStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.Logger;

import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AssertionServiceTest {

    @InjectMocks
    private AssertionService assertionService;

    @Mock
    private Logger log;
    @Mock
    private CommonVerifiers commonVerifiers;
    @Mock
    private ExternalFido2Service externalFido2InterceptionService;
    @Mock
    private AuthenticationPersistenceService authenticationPersistenceService;
    @Mock
    private RegistrationPersistenceService registrationPersistenceService;
    @Mock
    private ErrorResponseFactory errorResponseFactory;
    @Mock
    private DomainVerifier domainVerifier;
    @Mock
    private AssertionVerifier assertionVerifier;
    @Mock
    private MetricService metricService;
    @Mock
    private LockAuditEventCollector lockAuditEventCollector;
    @Mock
    private TraceEmitter traceEmitter;

    @Mock
    private UserSessionIdService userSessionIdService;
    @Mock
    private ChallengeGenerator challengeGenerator;
    @Mock
    private AppConfiguration appConfiguration;
    @Mock
    private HttpServletRequest httpRequest;
    @Mock
    private HttpServletResponse httpResponse;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void allowInterceptionHooks() {
        when(externalFido2InterceptionService.authenticateAssertionStart(any(), any())).thenReturn(true);
        when(externalFido2InterceptionService.authenticateAssertionFinish(any(), any())).thenReturn(true);
        when(externalFido2InterceptionService.verifyAssertionStart(any(), any())).thenReturn(true);
        when(externalFido2InterceptionService.verifyAssertionFinish(any(), any())).thenReturn(true);
    }

    /**
     * CONF-09: the clientData challenge must be explicitly compared to the issued challenge.
     * When the authentication entry found by challenge carries a different stored challenge,
     * verify() must reject the assertion instead of proceeding.
     */
    @Test
    void verify_ifClientChallengeDoesNotMatchIssuedChallenge_throws() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);

        JsonNode clientJsonNode = mapper.createObjectNode();
        when(commonVerifiers.verifyNullOrEmptyString(any())).thenReturn("keyId");
        when(commonVerifiers.verifyClientJSON(any())).thenReturn(clientJsonNode);
        when(commonVerifiers.getChallenge(any())).thenReturn("clientChallenge");

        Fido2AuthenticationData authData = new Fido2AuthenticationData();
        authData.setChallenge("issuedChallenge"); // differs from the clientData challenge
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(authenticationPersistenceService.findByChallenge("clientChallenge")).thenReturn(List.of(entry));

        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("challenge mismatch").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(assertionResult));
            assertEquals(400, ex.getResponse().getStatus());
        }
    }

    /**
     * CONF-09: the other branch of the guard — a stored entry with a null challenge must also be
     * rejected rather than treated as a match.
     */
    @Test
    void verify_ifIssuedChallengeIsNull_throws() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);

        when(commonVerifiers.verifyNullOrEmptyString(any())).thenReturn("keyId");
        when(commonVerifiers.verifyClientJSON(any())).thenReturn(mapper.createObjectNode());
        when(commonVerifiers.getChallenge(any())).thenReturn("clientChallenge");

        Fido2AuthenticationData authData = new Fido2AuthenticationData();
        authData.setChallenge(null); // no issued challenge stored
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(authenticationPersistenceService.findByChallenge("clientChallenge")).thenReturn(List.of(entry));

        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("challenge mismatch").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(assertionResult));
            assertEquals(400, ex.getResponse().getStatus());
        }
    }

    /**
     * CONF-09 positive path: when the clientData challenge MATCHES the issued challenge, the guard must
     * NOT reject — verify() proceeds past it. We prove that by stubbing the very next step
     * (domainVerifier.verifyDomain) to throw a unique sentinel and asserting the sentinel surfaces
     * (status 499), i.e. control reached past the challenge check rather than failing on it (400).
     */
    @Test
    void verify_ifClientChallengeMatchesIssuedChallenge_passesChallengeCheck() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);

        when(commonVerifiers.verifyNullOrEmptyString(any())).thenReturn("keyId");
        when(commonVerifiers.verifyClientJSON(any())).thenReturn(mapper.createObjectNode());
        when(commonVerifiers.getChallenge(any())).thenReturn("clientChallenge");

        Fido2AuthenticationData authData = new Fido2AuthenticationData();
        authData.setChallenge("clientChallenge"); // matches → guard must pass
        authData.setStatus(Fido2AuthenticationStatus.pending);
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(authenticationPersistenceService.findByChallenge("clientChallenge")).thenReturn(List.of(entry));

        // Sentinel thrown by the step immediately after the challenge check.
        doThrow(new WebApplicationException(Response.status(499).entity("reached domain check").build()))
                .when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(assertionResult));
            // 499 (not 400) proves the matching challenge was accepted and control moved past the guard.
            assertEquals(499, ex.getResponse().getStatus());
        }
    }

    /**
     * CONF-10: rawId and id must reference the same credential; a mismatch is rejected.
     */
    @Test
    void verify_ifRawIdDoesNotMatchId_throws() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);
        when(assertionResult.getRawId()).thenReturn("rawIdValue");
        when(assertionResult.getId()).thenReturn("idValue");
        when(commonVerifiers.verifyNullOrEmptyString("rawIdValue")).thenReturn("rawIdValue");
        when(commonVerifiers.verifyNullOrEmptyString("idValue")).thenReturn("idValue");
        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("rawId mismatch").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(assertionResult));
            assertEquals(400, ex.getResponse().getStatus());
        }
    }

    /**
     * CONF-10: in a username-scoped ceremony, the asserted credential must belong to that user
     * (be within the issued allowCredentials); a credential owned by a different user is rejected.
     */
    @Test
    void verify_ifAssertedCredentialOwnerDiffersFromCeremonyUser_throws() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);
        when(commonVerifiers.verifyNullOrEmptyString(any())).thenReturn("keyId");
        // verifyClientJSON() guarantees an "origin" field in real code (it throws otherwise) — the
        // stub must honor that contract so the ceremony can reach domain verification, exactly as it
        // would in production.
        when(commonVerifiers.verifyClientJSON(any())).thenReturn(mapper.createObjectNode().put("origin", "https://rp.example.com"));
        when(commonVerifiers.getChallenge(any())).thenReturn("clientChallenge");

        Fido2AuthenticationData authData = new Fido2AuthenticationData();
        authData.setChallenge("clientChallenge");
        authData.setUsername("alice");
        authData.setStatus(Fido2AuthenticationStatus.pending);
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");
        when(authenticationPersistenceService.findByChallenge("clientChallenge")).thenReturn(List.of(entry));

        Fido2RegistrationData regData = new Fido2RegistrationData();
        regData.setUsername("bob"); // different owner than the ceremony user
        Fido2RegistrationEntry regEntry = mock(Fido2RegistrationEntry.class);
        when(regEntry.getRegistrationData()).thenReturn(regData);
        when(registrationPersistenceService.findByPublicKeyId(any(), any())).thenReturn(Optional.of(regEntry));

        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("not allowed").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(assertionResult));
            assertEquals(400, ex.getResponse().getStatus());
        }
    }

    /**
     * CONF-10: when a userHandle is present, it must map to the credential owner; a mismatch is rejected.
     */
    @Test
    void verify_ifUserHandleDoesNotMatchCredentialOwner_throws() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);
        when(response.getUserHandle()).thenReturn("different-handle");
        when(commonVerifiers.verifyNullOrEmptyString(any())).thenReturn("keyId");
        // verifyClientJSON() guarantees an "origin" field in real code (it throws otherwise) — the
        // stub must honor that contract so the ceremony can reach domain verification, exactly as it
        // would in production.
        when(commonVerifiers.verifyClientJSON(any())).thenReturn(mapper.createObjectNode().put("origin", "https://rp.example.com"));
        when(commonVerifiers.getChallenge(any())).thenReturn("clientChallenge");

        Fido2AuthenticationData authData = new Fido2AuthenticationData();
        authData.setChallenge("clientChallenge");
        authData.setUsername("alice");
        authData.setStatus(Fido2AuthenticationStatus.pending);
        // Deliberately different from the clientData origin stubbed above — this is the stale RP
        // hostname captured at options-generation time, which the audit event must NOT report.
        authData.setOrigin("stale-rp-hostname");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");
        when(authenticationPersistenceService.findByChallenge("clientChallenge")).thenReturn(List.of(entry));

        Fido2RegistrationData regData = new Fido2RegistrationData();
        regData.setUsername("alice"); // same user → passes the allowCredentials check
        regData.setUserId("alice-handle"); // but the userHandle differs
        Fido2RegistrationEntry regEntry = mock(Fido2RegistrationEntry.class);
        when(regEntry.getRegistrationData()).thenReturn(regData);
        when(registrationPersistenceService.findByPublicKeyId(any(), any())).thenReturn(Optional.of(regEntry));

        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("userHandle mismatch").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(assertionResult));
            assertEquals(400, ex.getResponse().getStatus());
        }

        // The ceremony failed after domain verification succeeded, so the audit event must carry the
        // origin actually verified from clientData ("https://rp.example.com") — never the stale RP
        // hostname on Fido2AuthenticationData ("stale-rp-hostname"), which verifyDomain() only ever
        // compares against and never overwrites.
        ArgumentCaptor<LockAuditEvent> captor = ArgumentCaptor.forClass(LockAuditEvent.class);
        verify(lockAuditEventCollector).collect(captor.capture());
        assertEquals("https://rp.example.com", captor.getValue().getContextInformation().get("origin"));
    }

    /**
     * A rejected assertion must give the ceremony a terminal status instead of leaving it at
     * pending, where it was indistinguishable from a ceremony still in flight and was then deleted
     * unlabelled. The reason and category must match what the metrics store records for the same
     * event, and the entry must be promoted off the short unfinished-request window.
     */
    @Test
    void verify_ifAssertionRejected_marksEntryFailedWithReasonAndHistoryRetention() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        stubHistoryExpiration(1296000);
        when(metricService.categorizeError("Challenge in clientData does not match")).thenReturn("INVALID_INPUT");

        // Rejected after the ceremony is known, which is the case that used to leave the row pending.
        doThrow(fido2Rejection("Challenge in clientData does not match"))
                .when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(WebApplicationException.class, () -> assertionService.verify(challengedResult));
        }

        assertEquals(Fido2AuthenticationStatus.failed, authData.getStatus());
        assertEquals("Challenge in clientData does not match", authData.getErrorReason());
        assertEquals("INVALID_INPUT", authData.getErrorCategory());
        verify(entry).setExpiration(1296000);
        verify(authenticationPersistenceService).update(entry);

        // A genuine, still-pending-at-the-time-of-failure ceremony must report DENY — the counterpart
        // to verify_ifExternalScriptThrowsAfterPersistenceSucceeds_collectsAnAllowLockAuditEventNotDeny
        // below, which pins the opposite case.
        ArgumentCaptor<LockAuditEvent> captor = ArgumentCaptor.forClass(LockAuditEvent.class);
        verify(lockAuditEventCollector).collect(captor.capture());
        assertEquals("DENY", captor.getValue().getDecisionResult());
        assertEquals("alice", captor.getValue().getPrincipalId());
    }

    /**
     * A rejection raised through ErrorResponseFactory is a WebApplicationException whose getMessage()
     * is only the generic status line, identical for every such failure. The specific reason lives in
     * the {status, errorMessage} envelope, and both the entry and the metric must record that instead
     * — otherwise every rejection is stored as "HTTP 400 Bad Request" and categorized as OTHER.
     */
    @Test
    void verify_ifRejectedWithFido2Envelope_recordsSpecificReasonNotTheStatusLine() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        stubHistoryExpiration(1296000);

        WebApplicationException rejection = fido2Rejection("Couldn't find the key by PublicKeyId");
        // Guards the premise: the generic message is what naive extraction would have recorded.
        assertEquals("HTTP 400 Bad Request", rejection.getMessage());
        doThrow(rejection).when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(WebApplicationException.class, () -> assertionService.verify(challengedResult));
        }

        assertEquals("Couldn't find the key by PublicKeyId", authData.getErrorReason());
        verify(metricService).recordPasskeyAuthenticationFailure(any(), any(), anyLong(),
                eq("Couldn't find the key by PublicKeyId"), any(), any());
    }

    /**
     * The reason recorded on the entry must be the same string the failure metric carries, including
     * the fallback used when the exception has no message — otherwise the two sources still disagree.
     */
    @Test
    void verify_ifRejectionHasNoMessage_entryAndMetricShareTheSameReason() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        stubHistoryExpiration(1296000);
        when(metricService.categorizeError(any())).thenReturn("UNKNOWN_ERROR");

        doThrow(new RuntimeException((String) null)).when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(RuntimeException.class, () -> assertionService.verify(challengedResult));
        }

        assertEquals("Unknown error", authData.getErrorReason());
        verify(metricService).recordPasskeyAuthenticationFailure(any(), any(), anyLong(), eq("Unknown error"), any(), any());
    }

    /**
     * A failure raised before the ceremony is known must attribute the metric to the ceremony user
     * anyway. Previously username was only assigned after the registration lookup, so every earlier
     * failure was recorded against a null user.
     */
    @Test
    void verify_ifRejectedBeforeRegistrationLookup_attributesFailureToCeremonyUser() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        stubHistoryExpiration(1296000);

        doThrow(new WebApplicationException(Response.status(400).entity("boom").build()))
                .when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(WebApplicationException.class, () -> assertionService.verify(challengedResult));
        }

        verify(metricService).recordPasskeyAuthenticationFailure(eq("alice"), any(), anyLong(), any(), any(), any());
    }

    /**
     * The telemetry a client attaches to the assertion result must reach the failure metric call —
     * proves the DTO-to-MetricService wiring specifically (#14607's second sub-issue), not just
     * MetricService's own internal handling of a telemetry object once it has one, which is covered
     * separately in MetricServiceTest.
     */
    @Test
    void verify_ifRejectedWithTelemetryOnResult_passesItToTheFailureMetric() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        stubHistoryExpiration(1296000);

        NativeClientTelemetry telemetry = new NativeClientTelemetry();
        telemetry.setClientCorrelationId("corr-999");
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);
        when(assertionResult.getTelemetry()).thenReturn(telemetry);

        doThrow(new WebApplicationException(Response.status(400).entity("boom").build()))
                .when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            assertThrows(WebApplicationException.class, () -> assertionService.verify(assertionResult));
        }

        verify(metricService).recordPasskeyAuthenticationFailure(eq("alice"), any(), anyLong(), any(), any(), eq(telemetry));
    }

    /**
     * A challenge is single-use. Replaying one against an already-resolved ceremony must be rejected
     * outright — otherwise a retry after a rejection could carry the row from `failed` back to
     * `authenticated` with a stale error reason still on it, and repeat the completion side effects.
     */
    @Test
    void verify_ifCeremonyAlreadyTerminal_isRejectedAndOutcomePreserved() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        authData.setStatus(Fido2AuthenticationStatus.authenticated);
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("no longer open").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(challengedResult));
            assertEquals(400, ex.getResponse().getStatus());
        }

        assertEquals(Fido2AuthenticationStatus.authenticated, authData.getStatus());
        verify(authenticationPersistenceService, never()).update(any());
        // Rejected before any verification work is attempted.
        verify(domainVerifier, never()).verifyDomain(any(), any());
    }

    /**
     * The exact scenario CodeRabbit flagged: a replay against a ceremony already persisted as
     * {@code authenticated} by an EARLIER call (same fixture as the test above) is rejected by
     * {@code verifyCeremonyIsStillOpen()} — but {@code authenticationData.getStatus()} is still
     * {@code authenticated} from that earlier call, left over on the entity. Before this fix, the
     * catch block trusted that in-memory status alone and reported ALLOW for THIS rejected request,
     * even though nothing about it ever succeeded. It must report DENY: this invocation never called
     * {@code authenticationPersistenceService.update()} itself.
     */
    @Test
    void verify_ifCeremonyAlreadyTerminal_collectsADenyLockAuditEvent() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        authData.setStatus(Fido2AuthenticationStatus.authenticated);
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("no longer open").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(WebApplicationException.class, () -> assertionService.verify(challengedResult));
        }

        verify(authenticationPersistenceService, never()).update(any());

        ArgumentCaptor<LockAuditEvent> captor = ArgumentCaptor.forClass(LockAuditEvent.class);
        verify(lockAuditEventCollector).collect(captor.capture());
        assertEquals("DENY", captor.getValue().getDecisionResult());
        assertEquals("warning", captor.getValue().getSeverityLevel());
    }

    /**
     * The counterpart to the case above: once THIS invocation's own
     * {@code authenticationPersistenceService.update()} call has actually returned, a later failure
     * (here, the external interception script, which runs after persistence in the real method) must
     * still report ALLOW, since the authentication really was persisted by this request — unlike the
     * replay case above, where persistence was never reached at all.
     */
    @Test
    void verify_ifExternalScriptThrowsAfterPersistenceSucceeds_collectsAnAllowLockAuditEventNotDeny() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");
        when(entry.getSessionStateId()).thenReturn("sess-auth");

        stubCeremonyLookup(entry);
        // verifyNullOrEmptyString/verifyClientJSON/getChallenge/findByChallenge come from
        // stubCeremonyLookup above; this layers the "origin" field the plain stub lacks, needed once
        // the ceremony proceeds past domain verification.
        when(commonVerifiers.verifyClientJSON(any()))
                .thenReturn(mapper.createObjectNode().put("origin", "https://rp.example.com"));
        stubHistoryExpiration(1296000);

        Fido2RegistrationData registrationData = new Fido2RegistrationData();
        registrationData.setUsername("alice");
        Fido2RegistrationEntry registrationEntry = mock(Fido2RegistrationEntry.class);
        when(registrationEntry.getRegistrationData()).thenReturn(registrationData);
        when(registrationEntry.getRegistrationStatus()).thenReturn(Fido2RegistrationStatus.registered);
        when(registrationPersistenceService.findByPublicKeyId(any(), any())).thenReturn(Optional.of(registrationEntry));

        // Fails after authenticationPersistenceService.update() has already returned successfully.
        doThrow(new RuntimeException("interception script failed")).when(externalFido2InterceptionService)
                .verifyAssertionFinish(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(RuntimeException.class, () -> assertionService.verify(challengedResult));
        }

        verify(authenticationPersistenceService).update(entry);

        ArgumentCaptor<LockAuditEvent> captor = ArgumentCaptor.forClass(LockAuditEvent.class);
        verify(lockAuditEventCollector).collect(captor.capture());
        assertEquals("ALLOW", captor.getValue().getDecisionResult());
        assertEquals("info", captor.getValue().getSeverityLevel());
        // Persisted, so the TRACE outcome agrees with the ALLOW audit event: SUCCESS, for the entry's session.
        verify(traceEmitter).emit(eq(TraceRecordBuilder.CeremonyType.ASSERTION), eq(TraceRecordBuilder.Outcome.SUCCESS), eq("sess-auth"), any(), any(), any());
    }

    /** A TRACE failure must never change the ceremony: the response is still returned and the audit event is still collected. */
    @Test
    void verify_ifTraceEmitterThrows_ceremonyResponseIsUnchanged() {        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");
        when(entry.getSessionStateId()).thenReturn("sess-auth");

        stubCeremonyLookup(entry);
        // verifyNullOrEmptyString/verifyClientJSON/getChallenge/findByChallenge come from
        // stubCeremonyLookup above; this layers the "origin" field the plain stub lacks, needed once
        // the ceremony proceeds past domain verification.
        when(commonVerifiers.verifyClientJSON(any()))
                .thenReturn(mapper.createObjectNode().put("origin", "https://rp.example.com"));
        stubHistoryExpiration(1296000);

        Fido2RegistrationData registrationData = new Fido2RegistrationData();
        registrationData.setUsername("alice");
        Fido2RegistrationEntry registrationEntry = mock(Fido2RegistrationEntry.class);
        when(registrationEntry.getRegistrationData()).thenReturn(registrationData);
        when(registrationEntry.getRegistrationStatus()).thenReturn(Fido2RegistrationStatus.registered);
        when(registrationPersistenceService.findByPublicKeyId(any(), any())).thenReturn(Optional.of(registrationEntry));
        doThrow(new RuntimeException("trace queue unavailable")).when(traceEmitter).emit(any(), any(), any(), any(), any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertNotNull(assertionService.verify(challengedResult));
        }

        verify(authenticationPersistenceService).update(entry);
        verify(lockAuditEventCollector).collect(any());
        // Persisted, so the TRACE outcome agrees with the ALLOW audit event: SUCCESS, for the entry's session.
        verify(traceEmitter).emit(eq(TraceRecordBuilder.CeremonyType.ASSERTION), eq(TraceRecordBuilder.Outcome.SUCCESS), eq("sess-auth"), any(), any(), any());
    }

    /**
     * An RP ID hash mismatch (#14608) — a common symptom of a misconfigured native asset-link/AASA
     * association — must be recorded under its diagnostic code, not the raw "Hashes don't match"
     * message, so authentication failures can be counted by cause. Same fixture as the ALLOW test
     * above, but {@code assertionVerifier} fails before persistence instead of the interception
     * script failing after it.
     */
    @Test
    void verify_ifRpIdHashMismatch_recordsTheNativeFailureDiagnosticCode() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        when(commonVerifiers.verifyClientJSON(any()))
                .thenReturn(mapper.createObjectNode().put("origin", "https://rp.example.com"));
        stubHistoryExpiration(1296000);

        Fido2RegistrationData registrationData = new Fido2RegistrationData();
        registrationData.setUsername("alice");
        Fido2RegistrationEntry registrationEntry = mock(Fido2RegistrationEntry.class);
        when(registrationEntry.getRegistrationData()).thenReturn(registrationData);
        when(registrationEntry.getRegistrationStatus()).thenReturn(Fido2RegistrationStatus.registered);
        when(registrationPersistenceService.findByPublicKeyId(any(), any())).thenReturn(Optional.of(registrationEntry));

        doThrow(new Fido2NativeFailureException(NativeFailureDiagnostic.JFS_RPID_HASH_MISMATCH, "Hashes don't match"))
                .when(assertionVerifier).verifyAuthenticatorAssertionResponse(any(), any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(Fido2NativeFailureException.class, () -> assertionService.verify(challengedResult));
        }

        verify(metricService).recordPasskeyAuthenticationFailure(eq("alice"), any(), anyLong(),
                eq("JFS_RPID_HASH_MISMATCH"), any(), any());
    }

    /**
     * The other CodeRabbit-flagged gap: when {@code findByPublicKeyId} itself fails (unknown
     * credential), {@code registrationData} never gets resolved. Before this fix, rpId and
     * credentialId were read off that (never-resolved) registrationData, so the DENY event silently
     * lost both — even though both were already known before the lookup ever ran: rpId from the
     * resolved ceremony entry, credentialId from the client-asserted keyId.
     */
    @Test
    void verify_ifFindByPublicKeyIdFails_stillCollectsRpIdAndCredentialIdInDenyEvent() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        when(commonVerifiers.verifyClientJSON(any()))
                .thenReturn(mapper.createObjectNode().put("origin", "https://rp.example.com"));
        when(registrationPersistenceService.findByPublicKeyId(any(), any())).thenReturn(Optional.empty());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(Fido2RuntimeException.class, () -> assertionService.verify(challengedResult));
        }

        ArgumentCaptor<LockAuditEvent> captor = ArgumentCaptor.forClass(LockAuditEvent.class);
        verify(lockAuditEventCollector).collect(captor.capture());
        assertEquals("DENY", captor.getValue().getDecisionResult());
        assertEquals("rp", captor.getValue().getContextInformation().get("rpId"));
        assertEquals("keyId", captor.getValue().getContextInformation().get("credentialId"));
    }

    /**
     * The same guard covers a ceremony this server already rejected, which is the replay that could
     * otherwise overwrite `failed` with `authenticated`.
     */
    @Test
    void verify_ifCeremonyAlreadyFailed_isRejected() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        authData.setStatus(Fido2AuthenticationStatus.failed);
        authData.setErrorReason("Challenge in clientData does not match");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("no longer open").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            assertThrows(WebApplicationException.class, () -> assertionService.verify(challengedResult));
        }

        assertEquals(Fido2AuthenticationStatus.failed, authData.getStatus());
        assertEquals("Challenge in clientData does not match", authData.getErrorReason());
        verify(authenticationPersistenceService, never()).update(any());
    }

    /**
     * When the challenge never resolves to a ceremony there is no row to mark, and the original
     * rejection must still surface unchanged.
     */
    @Test
    void verify_ifChallengeNeverResolved_surfacesOriginalRejectionAndWritesNothing() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);
        when(assertionResult.getRawId()).thenReturn("rawIdValue");
        when(assertionResult.getId()).thenReturn("idValue");
        when(commonVerifiers.verifyNullOrEmptyString("rawIdValue")).thenReturn("rawIdValue");
        when(commonVerifiers.verifyNullOrEmptyString("idValue")).thenReturn("idValue");
        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("rawId mismatch").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(assertionResult));
            assertEquals(400, ex.getResponse().getStatus());
        }

        verify(authenticationPersistenceService, never()).update(any());
    }

    /**
     * Bookkeeping must never mask the rejection being returned to the client: if persisting the
     * failed status itself fails, the original exception still surfaces.
     */
    @Test
    void verify_ifMarkingFailedCannotPersist_originalRejectionStillSurfaces() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");

        stubCeremonyLookup(entry);
        stubHistoryExpiration(1296000);
        doThrow(new IllegalStateException("persistence down")).when(authenticationPersistenceService).update(any());

        doThrow(new WebApplicationException(Response.status(400).entity("boom").build()))
                .when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(challengedResult));
            // The client still sees the rejection, not the persistence failure.
            assertEquals(400, ex.getResponse().getStatus());
        }
    }

    /**
     * Pending rows are now deliberately retained past their ceremony window so the sweep can claim
     * them before the cleaner deletes them. That grace must not become extra time to authenticate, so
     * the window is enforced against the issue time directly.
     */
    @Test
    void verify_ifCeremonyOutlivedItsWindow_isRejected() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");
        // Issued 200s ago, one second past the configured 180s window.
        when(entry.getCreationDate()).thenReturn(new Date(System.currentTimeMillis() - 200_000L));

        stubCeremonyLookup(entry);
        stubCeremonyWindow(180);
        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("expired").build()));

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(challengedResult));
            assertEquals(400, ex.getResponse().getStatus());
        }

        // Never reaches the domain check, which is the step immediately after the window guard.
        verify(domainVerifier, never()).verifyDomain(any(), any());
    }

    /**
     * A ceremony still inside its window must pass the guard rather than be rejected as stale.
     */
    @Test
    void verify_ifCeremonyStillWithinItsWindow_passesWindowCheck() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(entry.getAuthenticationData()).thenReturn(authData);
        when(entry.getRpId()).thenReturn("rp");
        when(entry.getCreationDate()).thenReturn(new Date(System.currentTimeMillis() - 10_000L));

        stubCeremonyLookup(entry);
        stubCeremonyWindow(180);

        // Sentinel thrown by the step immediately after the window guard.
        doThrow(new WebApplicationException(Response.status(499).entity("reached domain check").build()))
                .when(domainVerifier).verifyDomain(any(), any());

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            AssertionResult challengedResult = assertionResultWithChallenge();
            WebApplicationException ex = assertThrows(WebApplicationException.class,
                    () -> assertionService.verify(challengedResult));
            assertEquals(499, ex.getResponse().getStatus());
        }
    }

    /**
     * A rejection shaped the way ErrorResponseFactory builds them: the reason is in the JSON entity,
     * never in the exception message.
     */
    private WebApplicationException fido2Rejection(String reason) {
        return new WebApplicationException(Response.status(400)
                .entity(Fido2ErrorResponse.failed(reason).toJson())
                .build());
    }

    private Fido2AuthenticationData pendingCeremony(String username) {
        Fido2AuthenticationData authData = new Fido2AuthenticationData();
        authData.setChallenge("clientChallenge");
        authData.setUsername(username);
        authData.setStatus(Fido2AuthenticationStatus.pending);
        return authData;
    }

    private AssertionResult assertionResultWithChallenge() {
        AssertionResult assertionResult = mock(AssertionResult.class);
        io.jans.fido2.model.assertion.Response response = mock(io.jans.fido2.model.assertion.Response.class);
        when(assertionResult.getResponse()).thenReturn(response);
        return assertionResult;
    }

    private void stubCeremonyLookup(Fido2AuthenticationEntry entry) {
        when(commonVerifiers.verifyNullOrEmptyString(any())).thenReturn("keyId");
        when(commonVerifiers.verifyClientJSON(any())).thenReturn(mapper.createObjectNode());
        when(commonVerifiers.getChallenge(any())).thenReturn("clientChallenge");
        when(authenticationPersistenceService.findByChallenge("clientChallenge")).thenReturn(List.of(entry));
    }

    private void stubHistoryExpiration(int seconds) {
        Fido2Configuration fido2Configuration = new Fido2Configuration();
        fido2Configuration.setAuthenticationHistoryExpiration(seconds);
        when(appConfiguration.getFido2Configuration()).thenReturn(fido2Configuration);
    }

    private void stubCeremonyWindow(int seconds) {
        Fido2Configuration fido2Configuration = new Fido2Configuration();
        fido2Configuration.setUnfinishedRequestExpiration(seconds);
        when(appConfiguration.getFido2Configuration()).thenReturn(fido2Configuration);
    }

    /**
     * A conditional-UI ceremony must count as an authentication attempt. It can produce a terminal
     * outcome — most often abandonment — so leaving it out of the attempt count overstates every rate
     * computed against attempts, in exactly the deployments that use conditional UI most.
     */
    @Test
    void generateOptions_recordsAuthenticationAttemptForUsernamelessCeremony() {
        AssertionOptionsGenerate optionsGenerate = mock(AssertionOptionsGenerate.class);
        when(commonVerifiers.prepareUserVerification(any())).thenReturn(UserVerification.required);
        when(commonVerifiers.verifyRpDomain(any(), any(), any())).thenReturn("rp");
        when(challengeGenerator.getAssertionChallenge()).thenReturn("challenge");
        stubCeremonyWindow(180);

        Fido2AuthenticationEntry entry = mock(Fido2AuthenticationEntry.class);
        when(authenticationPersistenceService.buildFido2AuthenticationEntry(any())).thenReturn(entry);

        try (MockedStatic<CommonUtilService> mockedStatic = mockStatic(CommonUtilService.class)) {
            mockedStatic.when(() -> CommonUtilService.toJsonNode(any())).thenReturn(mapper.createObjectNode());

            assertionService.generateOptions(optionsGenerate);
        }

        // Null username is correct here: no user is known, which is what makes it usernameless.
        verify(metricService).recordPasskeyAuthenticationAttempt(eq(null), any(), anyLong(), any());
    }

    /**
     * A missing payload used to reach an unguarded dereference and surface as a 500.
     * It must be rejected as a bad request instead.
     */
    @Test
    void options_ifAssertionOptionsIsNull_throwsInvalidRequest() {
        when(errorResponseFactory.invalidRequest(any()))
                .thenReturn(new WebApplicationException(Response.status(400).entity("options mandatory").build()));

        WebApplicationException ex = assertThrows(WebApplicationException.class,
                () -> assertionService.options(null));
        assertEquals(400, ex.getResponse().getStatus());
    }
}
