/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service.audit.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.Logger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.fido2.model.conf.AppConfiguration;
import io.jans.fido2.model.conf.Fido2Configuration;
import io.jans.service.EncryptionService;
import io.jans.util.security.SecurityProviderUtility;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TraceEmitterTest {

	@InjectMocks
	private TraceEmitter emitter;

	@Mock
	private Logger log;
	@Mock
	private AppConfiguration appConfiguration;
	@Mock
	private TraceLockTransport transport;
	@Mock
	private EncryptionService encryptionService;

	@TempDir
	Path dir;

	private Fido2Configuration configuration;
	private PrivateKey key;
	private KeyPair keyPair;

	@BeforeAll
	static void installProvider() {
		SecurityProviderUtility.installBCProvider(true);
	}

	@BeforeEach
	void setUp() throws Exception {
		keyPair = KeyPairGenerator.getInstance("Ed25519", SecurityProviderUtility.getBCProvider()).generateKeyPair();
		key = keyPair.getPrivate();
		configuration = new Fido2Configuration();
		configuration.setFido2TraceEnabled(true);
		configuration.setFido2TraceProducerId("fido-node-1");
		configuration.setFido2TraceKeyStorePath(dir.resolve("keystore.bcfks").toString());
		configuration.setFido2TraceKeyAlias("trace-key-1");
		when(appConfiguration.getFido2Configuration()).thenReturn(configuration);
		when(appConfiguration.getIssuer()).thenReturn("https://issuer.example.com");
		emitter.delivery = Runnable::run;
		emitter.keySupplier = () -> key;
	}

	@Test
	void emit_ifTraceDisabled_deliversNothing() {
		configuration.setFido2TraceEnabled(false);

		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		verifyNoInteractions(transport);
	}

	@Test
	void emit_ifNoSession_deliversNothing() {
		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, null);

		verifyNoInteractions(transport);
	}

	@Test
	void emit_ifSession_deliversSignedFidoCeremonyRecord() {
		emitter.emit(TraceRecordBuilder.CeremonyType.ASSERTION, TraceRecordBuilder.Outcome.FAILURE, "sess-1");

		ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
		verify(transport).deliver(captor.capture(), any());
		String json = captor.getValue();
		assertTrue(json.contains("\"event_kind\":\"FIDO_CEREMONY\""), json);
		assertTrue(json.contains("\"session_id\":\"sess-1\""), json);
		assertTrue(json.contains("\"ceremony_outcome\":\"FAILURE\""), json);
		assertTrue(json.contains("\"signature\""), json);
	}

	@Test
	void emit_signsTheKeyAliasAsKid() throws Exception {
		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
		verify(transport).deliver(sent.capture(), any());
		ObjectNode record = parse(sent.getValue());
		assertEquals("trace-key-1", record.path("kid").asText());
		assertTrue(signatureValid(record, keyPair.getPublic()));

		record.put("kid", "trace-key-2");
		assertFalse(signatureValid(record, keyPair.getPublic()), "kid must be covered by the signature");
	}

	@Test
	void emit_ifSigningFails_doesNotThrowAndDeliversNothing() {
		emitter.keySupplier = () -> {
			throw new IllegalStateException("no key");
		};

		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		verifyNoInteractions(transport);
	}

	@Test
	void encryptedKeyStorePassword_isDecryptedBeforeTheKeyIsLoaded() throws Exception {
		useKeyStoreFile("encrypted-form");
		when(encryptionService.decrypt("encrypted-form", true)).thenReturn("keystore-pass");

		emitter.emit(TraceRecordBuilder.CeremonyType.ASSERTION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		assertSignedRecordDelivered();
		verify(log, never()).warn(anyString());
	}

	/** 2.7.0 and 2.7.1 used the value as entered, so a plain password must keep working after an upgrade. */
	@Test
	void plainKeyStorePassword_stillLoadsTheKeyAndWarnsWithoutThePassword() throws Exception {
		useKeyStoreFile("keystore-pass");
		when(encryptionService.decrypt("keystore-pass", true)).thenReturn("keystore-pass");

		emitter.emit(TraceRecordBuilder.CeremonyType.ASSERTION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		assertSignedRecordDelivered();
		verify(log).warn(contains("fido2TraceKeyStorePassword is not encrypted"));
		verify(log, never()).warn(contains("keystore-pass"));
	}

	@Test
	void wrongKeyStorePassword_deliversNothing() throws Exception {
		useKeyStoreFile("encrypted-form");
		when(encryptionService.decrypt("encrypted-form", true)).thenReturn("wrong");

		emitter.emit(TraceRecordBuilder.CeremonyType.ASSERTION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		verifyNoInteractions(transport);
	}

	private void useKeyStoreFile(String storedPassword) throws Exception {
		TraceKeyLoaderTest.writeKeystore(dir.resolve("keystore.bcfks"), "trace-key-1", keyPair,
				"keystore-pass".toCharArray());
		configuration.setFido2TraceKeyStorePassword(storedPassword);
		emitter.keySupplier = null;
	}

	private void assertSignedRecordDelivered() throws Exception {
		ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
		verify(transport).deliver(sent.capture(), any());
		assertTrue(signatureValid(parse(sent.getValue()), keyPair.getPublic()));
	}

	@Test
	void emit_ifQueueRejects_countsTheDropAndDoesNotThrow() {
		emitter.delivery = task -> {
			throw new RejectedExecutionException("queue full");
		};

		assertDoesNotThrow(() -> emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-5"));

		assertEquals(1, emitter.droppedRecords());
		verifyNoInteractions(transport);
	}

	@Test
	void deliver_ifConfigurationChangedBeforeTheRecordWasSent_dropsIt() {
		List<Runnable> queued = new ArrayList<>();
		emitter.delivery = queued::add;
		emitter.emit(TraceRecordBuilder.CeremonyType.ASSERTION, TraceRecordBuilder.Outcome.SUCCESS, "sess-6");
		when(appConfiguration.getFido2Configuration()).thenReturn(new Fido2Configuration());

		queued.forEach(Runnable::run);

		verifyNoInteractions(transport);
	}

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static ObjectNode parse(String json) throws Exception {
		return (ObjectNode) MAPPER.readTree(json);
	}

	private static boolean signatureValid(ObjectNode record, PublicKey publicKey) throws Exception {
		ObjectNode unsigned = record.deepCopy();
		String signature = unsigned.remove("signature").asText();
		Signature verifier = Signature.getInstance("Ed25519", SecurityProviderUtility.getBCProvider());
		verifier.initVerify(publicKey);
		verifier.update(TraceCanonicalizer.canonicalBytes(unsigned));
		return verifier.verify(Base64.getUrlDecoder().decode(signature));
	}

	@Test
	void emit_ifConfigurationChangedBeforeSigning_leavesNoGapInTheChain() throws Exception {
		emitter.delivery = Runnable::run;
		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-A");
		ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
		verify(transport).deliver(sent.capture(), any());
		ObjectNode recordA = parse(sent.getValue());

		List<Runnable> queued = new ArrayList<>();
		emitter.delivery = queued::add;
		emitter.emit(TraceRecordBuilder.CeremonyType.ASSERTION, TraceRecordBuilder.Outcome.SUCCESS, "sess-B");
		Fido2Configuration replacement = new Fido2Configuration();
		replacement.setFido2TraceEnabled(true);
		replacement.setFido2TraceProducerId(configuration.getFido2TraceProducerId());
		replacement.setFido2TraceKeyStorePath(configuration.getFido2TraceKeyStorePath());
		replacement.setFido2TraceKeyAlias(configuration.getFido2TraceKeyAlias());
		replacement.setFido2TraceEndpoint("https://lock.example.com/other/audit/trace");
		when(appConfiguration.getFido2Configuration()).thenReturn(replacement);
		queued.forEach(Runnable::run);

		emitter.delivery = Runnable::run;
		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-C");
		verify(transport, times(2)).deliver(sent.capture(), any());
		ObjectNode recordC = parse(sent.getAllValues().get(sent.getAllValues().size() - 1));

		long sequenceA = recordA.path("producer_chain").path("sequence_number").asLong();
		assertEquals(sequenceA + 1, recordC.path("producer_chain").path("sequence_number").asLong(),
				"the dropped record must not consume a sequence number");
		String expectedPrev = TraceHashes.sha256Prefixed(TraceCanonicalizer.canonicalBytes(recordA));
		assertEquals(expectedPrev, recordC.path("producer_chain").path("prev_record_hash").asText());
		assertTrue(signatureValid(recordC, keyPair.getPublic()));

		ObjectNode tampered = recordC.deepCopy();
		((ObjectNode) tampered.path("trace").path("event")).put("ceremony_outcome", "FAILURE");
		assertFalse(signatureValid(tampered, keyPair.getPublic()));
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void emit_ifDeliveryQueueIsFull_dropsTheRecordWithoutRunningDeliveryOnTheCallingThread() throws Exception {
		emitter.delivery = null;
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch started = new CountDownLatch(1);
		doAnswer(invocation -> {
			started.countDown();
			release.await(30, TimeUnit.SECONDS);
			return TraceLockTransport.Outcome.ACCEPTED;
		}).when(transport).deliver(anyString(), any());
		try {
			emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-0");
			assertTrue(started.await(10, TimeUnit.SECONDS));
			for (int i = 0; i < TraceEmitter.QUEUE_CAPACITY; i++) {
				emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-q" + i);
			}
			assertEquals(0, emitter.droppedRecords());

			emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-overflow");

			assertEquals(1, emitter.droppedRecords());
		} finally {
			release.countDown();
			emitter.stopAndDiscardForTest();
		}
	}

	@Test
	void emit_ifProducerIdMissing_sendsNothingAndDoesNotDerivePlaceholder() {
		configuration.setFido2TraceProducerId(null);

		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-9");

		verifyNoInteractions(transport);
	}

	@Test
	void deliver_ifSettingsUnchangedAfterReloadWithANewObject_stillDeliversTheQueuedRecord() {
		List<Runnable> queued = new ArrayList<>();
		emitter.delivery = queued::add;
		emitter.emit(TraceRecordBuilder.CeremonyType.ASSERTION, TraceRecordBuilder.Outcome.SUCCESS, "sess-R");
		Fido2Configuration reloaded = new Fido2Configuration();
		reloaded.setFido2TraceEnabled(true);
		reloaded.setFido2TraceProducerId(configuration.getFido2TraceProducerId());
		reloaded.setFido2TraceKeyStorePath(configuration.getFido2TraceKeyStorePath());
		reloaded.setFido2TraceKeyAlias(configuration.getFido2TraceKeyAlias());
		when(appConfiguration.getFido2Configuration()).thenReturn(reloaded);

		queued.forEach(Runnable::run);

		verify(transport).deliver(anyString(), any());
	}

	@Test
	void deliver_ifTracingDisabledAfterQueueing_neitherSignsNorSends() {
		List<Runnable> queued = new ArrayList<>();
		emitter.delivery = queued::add;
		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-D");
		Fido2Configuration disabled = new Fido2Configuration();
		disabled.setFido2TraceEnabled(false);
		disabled.setFido2TraceProducerId(configuration.getFido2TraceProducerId());
		disabled.setFido2TraceKeyStorePath(configuration.getFido2TraceKeyStorePath());
		disabled.setFido2TraceKeyAlias(configuration.getFido2TraceKeyAlias());
		when(appConfiguration.getFido2Configuration()).thenReturn(disabled);

		queued.forEach(Runnable::run);

		verifyNoInteractions(transport);
	}

	@Test
	void emit_ifPreRegisteredAndNoRegisteredChain_sendsNothingUntilTheChainIsProvisioned() throws Exception {
		configuration.setFido2TraceChainGenesis("pre_registered");

		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		verifyNoInteractions(transport);
		verify(log).error(anyString(), any(IllegalStateException.class));

		Files.writeString(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME),
				"{\"node_id\":\"fido-node-1\",\"producer_chain_id\":\"chain-registered\",\"next_sequence\":1,"
						+ "\"prev_record_hash\":\"" + TraceChainState.ZERO_HASH + "\"}");
		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-2");

		ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
		verify(transport).deliver(sent.capture(), any());
		ObjectNode record = parse(sent.getValue());
		assertEquals("chain-registered", record.path("producer_chain").path("producer_chain_id").asText());
		assertEquals(1, record.path("producer_chain").path("sequence_number").asLong());
		assertTrue(signatureValid(record, keyPair.getPublic()));
	}

	@Test
	void emit_ifChainGenesisIsUnknown_sendsNothingAndCreatesNoChain() {
		configuration.setFido2TraceChainGenesis("preregistered");

		emitter.emit(TraceRecordBuilder.CeremonyType.REGISTRATION, TraceRecordBuilder.Outcome.SUCCESS, "sess-1");

		verifyNoInteractions(transport);
		verify(log).error(anyString(), any(IllegalStateException.class));
		assertFalse(Files.exists(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME)));
	}
}
