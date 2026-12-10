/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

import static io.jans.as.server.attestation.tpm.TpmConstants.*;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

import java.security.KeyPair;
import java.util.Arrays;

import org.testng.annotations.Test;

import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.server.attestation.AttestationUtil;
import io.jans.as.server.attestation.TpmTestSupport;

public class TpmCertifyVerifierTest {

    private static final byte[] NONCE = AttestationUtil.decodeBase64(AttestationUtil.randomBase64Url(32));

    private final TpmCertifyVerifier verifier = new TpmCertifyVerifier();

    @Test
    public void verify_withEcdsaAkAndEcAppKey_succeeds() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE, TpmTestSupport.ecKeyPair(), TpmTestSupport.APP_KEY_ATTRIBUTES,
                TpmTestSupport.ecKeyPair(), TpmTestSupport.AK_ATTRIBUTES);

        TpmCertifyResult result = verify(c, NONCE, c.appJkt());

        assertTrue(result.isValid(), result.toString());
        assertEquals(result.getCertifiedJkt(), c.appJkt());
        assertNotNull(result.getAttestationKey());
    }

    @Test
    public void verify_withRsassaAkAndRsaAppKey_succeeds() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE, TpmTestSupport.rsaKeyPair(), TpmTestSupport.APP_KEY_ATTRIBUTES,
                TpmTestSupport.rsaKeyPair(), TpmTestSupport.AK_ATTRIBUTES);

        assertTrue(verify(c, NONCE, c.appJkt()).isValid());
    }

    @Test
    public void verify_withRsapssSignature_succeeds() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        c.signature = TpmTestSupport.signPss(c.signer.getPrivate(), c.certifyInfo);

        assertTrue(verify(c, NONCE, c.appJkt()).isValid());
    }

    @Test
    public void verify_whenExtraDataIsNotTheNonce_failsWithNonceMismatch() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        byte[] otherNonce = AttestationUtil.decodeBase64(AttestationUtil.randomBase64Url(32));

        TpmCertifyResult result = verify(c, otherNonce, c.appJkt());

        assertFalse(result.isValid());
        assertEquals(result.getReason(), AttestationReason.NONCE_MISMATCH);
    }

    @Test
    public void verify_whenAkSignatureIsTampered_failsWithKeyNotCertified() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        c.signature[c.signature.length - 1] ^= 0x01;

        TpmCertifyResult result = verify(c, NONCE, c.appJkt());

        assertFalse(result.isValid());
        assertEquals(result.getReason(), AttestationReason.KEY_NOT_CERTIFIED);
    }

    @Test
    public void verify_whenSignedByAnotherKeyThanAkPublic_failsWithKeyNotCertified() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        KeyPair impostor = TpmTestSupport.rsaKeyPair();
        c.signature = TpmTestSupport.sign(impostor.getPrivate(), c.certifyInfo);

        assertEquals(verify(c, NONCE, c.appJkt()).getReason(), AttestationReason.KEY_NOT_CERTIFIED);
    }

    @Test
    public void verify_whenCertifiedNameIsNotNameOfKeyPublic_failsWithKeyNotCertified() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        byte[] otherKeyPublic = TpmTestSupport.tpmtPublic(TpmTestSupport.ecKeyPair().getPublic(), TpmTestSupport.APP_KEY_ATTRIBUTES);
        c.certifyInfo = TpmTestSupport.certifyInfo(NONCE, TpmTestSupport.name(otherKeyPublic));
        c.signature = TpmTestSupport.sign(c.signer.getPrivate(), c.certifyInfo);

        TpmCertifyResult result = verify(c, NONCE, c.appJkt());

        assertEquals(result.getReason(), AttestationReason.KEY_NOT_CERTIFIED);
    }

    @Test
    public void verify_whenKeyIsNotFixedTpm_failsWithKeyNotCertified() {
        assertAttributesRejected(TpmTestSupport.APP_KEY_ATTRIBUTES & ~ATTR_FIXED_TPM);
    }

    @Test
    public void verify_whenKeyIsNotFixedParent_failsWithKeyNotCertified() {
        assertAttributesRejected(TpmTestSupport.APP_KEY_ATTRIBUTES & ~ATTR_FIXED_PARENT);
    }

    @Test
    public void verify_whenKeyWasImported_failsWithKeyNotCertified() {
        assertAttributesRejected(TpmTestSupport.APP_KEY_ATTRIBUTES & ~ATTR_SENSITIVE_DATA_ORIGIN);
    }

    @Test
    public void verify_whenKeyIsRestricted_failsWithKeyNotCertified() {
        assertAttributesRejected(TpmTestSupport.APP_KEY_ATTRIBUTES | ATTR_RESTRICTED);
    }

    @Test
    public void verify_whenKeyIsDecryptKey_failsWithKeyNotCertified() {
        assertAttributesRejected(TpmTestSupport.APP_KEY_ATTRIBUTES | ATTR_DECRYPT);
    }

    @Test
    public void verify_whenKeyIsNotSigningKey_failsWithKeyNotCertified() {
        assertAttributesRejected(TpmTestSupport.APP_KEY_ATTRIBUTES & ~ATTR_SIGN);
    }

    @Test
    public void verify_whenCertifiedKeyIsNotAttestedKey_failsWithKeyMismatch() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        String otherJkt = TpmTestSupport.jkt(TpmTestSupport.ecKeyPair().getPublic());

        TpmCertifyResult result = verify(c, NONCE, otherJkt);

        assertFalse(result.isValid());
        assertEquals(result.getReason(), AttestationReason.KEY_MISMATCH);
        assertEquals(result.getCertifiedJkt(), c.appJkt());
    }

    @Test
    public void verify_whenMagicIsWrong_failsAsInvalidEvidence() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        c.certifyInfo[0] = 0x00;
        c.signature = TpmTestSupport.sign(c.signer.getPrivate(), c.certifyInfo);

        assertEquals(verify(c, NONCE, c.appJkt()).getReason(), AttestationReason.INVALID_EVIDENCE);
    }

    @Test
    public void verify_whenAttestTypeIsNotCertify_failsAsInvalidEvidence() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        c.certifyInfo[4] = (byte) 0x80;
        c.certifyInfo[5] = (byte) 0x18;
        c.signature = TpmTestSupport.sign(c.signer.getPrivate(), c.certifyInfo);

        assertEquals(verify(c, NONCE, c.appJkt()).getReason(), AttestationReason.INVALID_EVIDENCE);
    }

    @Test
    public void verify_whenStructureIsTruncated_failsAsInvalidEvidence() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        c.certifyInfo = Arrays.copyOf(c.certifyInfo, c.certifyInfo.length - 5);

        assertEquals(verify(c, NONCE, c.appJkt()).getReason(), AttestationReason.INVALID_EVIDENCE);
    }

    @Test
    public void verify_whenStructureHasTrailingBytes_failsAsInvalidEvidence() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        c.keyPublic = Arrays.copyOf(c.keyPublic, c.keyPublic.length + 3);

        assertEquals(verify(c, NONCE, c.appJkt()).getReason(), AttestationReason.INVALID_EVIDENCE);
    }

    @Test
    public void verify_whenTpm2bLengthOverflows_failsAsInvalidEvidence() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        c.certifyInfo[6] = (byte) 0xFF;
        c.certifyInfo[7] = (byte) 0xFF;

        assertEquals(verify(c, NONCE, c.appJkt()).getReason(), AttestationReason.INVALID_EVIDENCE);
    }

    @Test
    public void verify_whenStructuresAreAbsent_failsAsInvalidEvidence() {
        TpmCertifyResult result = verifier.verify(null, null, null, null, NONCE, "x");

        assertEquals(result.getReason(), AttestationReason.INVALID_EVIDENCE);
    }

    @Test
    public void tpmPublic_acceptsSizePrefixedTpm2bPublic() {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE);
        byte[] tpm2b = new byte[c.keyPublic.length + 2];
        tpm2b[0] = (byte) (c.keyPublic.length >> 8);
        tpm2b[1] = (byte) c.keyPublic.length;
        System.arraycopy(c.keyPublic, 0, tpm2b, 2, c.keyPublic.length);

        TpmPublic parsed = TpmPublic.parse(tpm2b);

        assertEquals(parsed.name(), TpmPublic.parse(c.keyPublic).name());
    }

    @Test(expectedExceptions = TpmFormatException.class)
    public void tpmPublic_rejectsEccPointNotOnCurve() {
        byte[] keyPublic = TpmTestSupport.tpmtPublic(TpmTestSupport.ecKeyPair().getPublic(), TpmTestSupport.APP_KEY_ATTRIBUTES);
        keyPublic[keyPublic.length - 1] ^= 0x01;

        TpmPublic.parse(keyPublic).toPublicKey();
    }

    @Test
    public void tpmPublic_classifiesAttestationAndApplicationKeys() {
        TpmPublic ak = TpmPublic.parse(TpmTestSupport.tpmtPublic(TpmTestSupport.rsaKeyPair().getPublic(), TpmTestSupport.AK_ATTRIBUTES));
        TpmPublic app = TpmPublic.parse(TpmTestSupport.tpmtPublic(TpmTestSupport.ecKeyPair().getPublic(), TpmTestSupport.APP_KEY_ATTRIBUTES));
        TpmPublic decrypt = TpmPublic.parse(TpmTestSupport.tpmtPublic(TpmTestSupport.rsaKeyPair().getPublic(), TpmTestSupport.DECRYPT_KEY_ATTRIBUTES));

        assertTrue(ak.isAttestationKey());
        assertFalse(ak.isNonExportableSigningKey());
        assertTrue(app.isNonExportableSigningKey());
        assertFalse(app.isAttestationKey());
        assertFalse(decrypt.isAttestationKey());
    }

    private TpmCertifyResult verify(TpmTestSupport.Certification c, byte[] nonce, String jkt) {
        return verifier.verify(c.certifyInfo, c.signature, c.keyPublic, c.akPublic, nonce, jkt);
    }

    private void assertAttributesRejected(long attributes) {
        TpmTestSupport.Certification c = TpmTestSupport.certify(NONCE, TpmTestSupport.ecKeyPair(), attributes,
                TpmTestSupport.rsaKeyPair(), TpmTestSupport.AK_ATTRIBUTES);

        TpmCertifyResult result = verify(c, NONCE, c.appJkt());

        assertFalse(result.isValid());
        assertEquals(result.getReason(), AttestationReason.KEY_NOT_CERTIFIED);
    }
}
