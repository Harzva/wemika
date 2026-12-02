package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.ApprovalDecision
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.Signature
import java.util.Base64

class A2uiBiometricSignerTest {
    private val validDigest = "a".repeat(64)
    private val now = 1_733_068_800_000L

    private fun sampleRequest(
        risk: String = "high",
        expiresAt: Long = now + 60_000L,
        approvalId: String = "apr_123",
        workspaceRealPath: String = "/Users/mac/workspace/project",
        digest: String = validDigest,
    ) = A2uiApprovalRequest(
        approvalId = approvalId,
        taskId = "task_1",
        botId = "bot_1",
        title = "Run shell command",
        summary = "rm -rf build",
        riskLevel = risk,
        actionDigestSha256 = digest,
        workspaceRealPath = workspaceRealPath,
        expiresAt = expiresAt,
    )

    @Test
    fun signsCanonicalStringAndVerifiesWithP256SpkiPublicKey() = runTest {
        val backend = SoftwareDeviceKeyBackend()
        var biometricInvoked = false
        val delegate = object : BiometricPromptDelegate {
            override suspend fun authenticate(
                signature: Signature,
                request: A2uiApprovalRequest,
            ): BiometricPromptDelegate.AuthOutcome {
                biometricInvoked = true
                return BiometricPromptDelegate.AuthOutcome.Authenticated(signature)
            }
        }
        val signer = A2uiBiometricSigner(backend, delegate, clock = { now })
        val req = sampleRequest(risk = "high")

        val res = signer.sign(req, ApprovalDecision.Approve, deviceId = "device_abc")
        assertTrue(res is A2uiBiometricSigner.SignResult.Signed)
        assertTrue(biometricInvoked)
        val signed = res as A2uiBiometricSigner.SignResult.Signed

        val expectedCanonical = "apr_123|$validDigest|/Users/mac/workspace/project|${now + 60_000L}|approve"
        assertEquals(expectedCanonical, signed.canonicalString)

        val pubKey = E2eeCrypto.decodeP256Spki(backend.publicKeySpkiB64())
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(pubKey)
            update(expectedCanonical.toByteArray(Charsets.UTF_8))
        }
        assertTrue(verifier.verify(Base64.getDecoder().decode(signed.proof.signatureB64)))
        assertTrue(UuidV7.isValid(signed.proof.clientMutationId))
    }

    @Test
    fun failsClosedWhenBiometricCancelledUnavailableOrErrorForMediumOrHighRisk() = runTest {
        val backend = SoftwareDeviceKeyBackend()

        val cancelledSigner = A2uiBiometricSigner(
            backend,
            object : BiometricPromptDelegate {
                override suspend fun authenticate(signature: Signature, request: A2uiApprovalRequest) =
                    BiometricPromptDelegate.AuthOutcome.Cancelled
            },
            clock = { now },
        )
        val cancelRes = cancelledSigner.sign(sampleRequest(risk = "medium"), ApprovalDecision.Approve, "device_1")
        assertTrue(cancelRes is A2uiBiometricSigner.SignResult.Rejected)
        assertEquals("BIOMETRIC_CANCELLED", (cancelRes as A2uiBiometricSigner.SignResult.Rejected).code)

        val unavailableSigner = A2uiBiometricSigner(backend, FailClosedBiometricPromptDelegate, clock = { now })
        val unavailRes = unavailableSigner.sign(sampleRequest(risk = "critical"), ApprovalDecision.Approve, "device_1")
        assertTrue(unavailRes is A2uiBiometricSigner.SignResult.Rejected)
        assertEquals("BIOMETRIC_UNAVAILABLE", (unavailRes as A2uiBiometricSigner.SignResult.Rejected).code)
    }

    @Test
    fun denyAlwaysSignsWithoutBiometricPromptEvenWhenBiometricUnavailable() = runTest {
        val backend = SoftwareDeviceKeyBackend()
        val signer = A2uiBiometricSigner(backend, FailClosedBiometricPromptDelegate, clock = { now })
        val res = signer.sign(sampleRequest(risk = "high"), ApprovalDecision.Deny, "device_1")
        assertTrue(res is A2uiBiometricSigner.SignResult.Signed)
        val signed = res as A2uiBiometricSigner.SignResult.Signed
        assertTrue(signed.canonicalString.endsWith("|deny"))

        val pubKey = E2eeCrypto.decodeP256Spki(backend.publicKeySpkiB64())
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(pubKey)
            update(signed.canonicalString.toByteArray(Charsets.UTF_8))
        }
        assertTrue(verifier.verify(Base64.getDecoder().decode(signed.proof.signatureB64)))
    }

    @Test
    fun rejectsExpiredInvalidDigestAndUnsafeDelimiters() = runTest {
        val backend = SoftwareDeviceKeyBackend()
        val signer = A2uiBiometricSigner(backend, FailClosedBiometricPromptDelegate, clock = { now })

        val expired = signer.sign(sampleRequest(risk = "low", expiresAt = now - 1), ApprovalDecision.Deny, "device_1")
        assertEquals("APPROVAL_EXPIRED", (expired as A2uiBiometricSigner.SignResult.Rejected).code)

        val badDigest = signer.sign(sampleRequest(risk = "low", digest = "not-sha256"), ApprovalDecision.Deny, "device_1")
        assertEquals("APPROVAL_CAS_MISMATCH", (badDigest as A2uiBiometricSigner.SignResult.Rejected).code)

        val unsafePipe = signer.sign(sampleRequest(risk = "low", workspaceRealPath = "/bad|path"), ApprovalDecision.Deny, "device_1")
        assertEquals("APPROVAL_CAS_MISMATCH", (unsafePipe as A2uiBiometricSigner.SignResult.Rejected).code)

        assertFalse(signer.requiresBiometric(sampleRequest(risk = "low"), ApprovalDecision.Approve))
        assertTrue(signer.requiresBiometric(sampleRequest(risk = "confirm"), ApprovalDecision.Approve))
    }
}
