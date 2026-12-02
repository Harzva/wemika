package com.wangzan101.mika.botstudio

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.ApprovalDecision
import com.wangzan101.mika.core.personal.SignedApprovalProof
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Locale

/** Abstracts P-256 ECDSA key storage & signing so JVM tests run without AndroidKeyStore. */
interface DeviceKeyBackend {
    val keyId: String
    fun publicKeySpkiB64(): String
    fun createSignature(): Signature
}

/** Abstracts BiometricPrompt crypto authentication so `src/main` stays free of `androidx.biometric`. */
interface BiometricPromptDelegate {
    sealed interface AuthOutcome {
        data class Authenticated(val signature: Signature) : AuthOutcome
        data object Cancelled : AuthOutcome
        data class Unavailable(val reason: String) : AuthOutcome
        data class Error(val code: Int, val message: String) : AuthOutcome
    }

    suspend fun authenticate(
        signature: Signature,
        request: A2uiApprovalRequest,
    ): AuthOutcome
}

object FailClosedBiometricPromptDelegate : BiometricPromptDelegate {
    override suspend fun authenticate(
        signature: Signature,
        request: A2uiApprovalRequest,
    ): BiometricPromptDelegate.AuthOutcome =
        BiometricPromptDelegate.AuthOutcome.Unavailable("BiometricPrompt is unavailable in this edition")
}

/**
 * Hardware-backed AndroidKeyStore ECDSA P-256 key (`PURPOSE_SIGN`, `SHA256withECDSA`).
 * Intentionally created without `setUserAuthenticationRequired(true)` so `Deny` always signs,
 * while `Approve` on medium/high/critical/danger/confirm risks enforces `BiometricPrompt.CryptoObject`.
 */
class AndroidKeyStoreDeviceKeyBackend(
    private val alias: String = DEFAULT_KEY_ALIAS,
) : DeviceKeyBackend {
    override val keyId: String get() = alias

    @Synchronized
    private fun ensureKeyPair(): Pair<PrivateKey, PublicKey> {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingPrivate = ks.getKey(alias, null) as? PrivateKey
        val existingPublic = ks.getCertificate(alias)?.publicKey
        if (existingPrivate != null && existingPublic != null) {
            return existingPrivate to existingPublic
        }
        if (ks.containsAlias(alias)) {
            runCatching { ks.deleteEntry(alias) }
        }
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        generator.initialize(spec)
        val kp = generator.generateKeyPair()
        return kp.private to kp.public
    }

    override fun publicKeySpkiB64(): String {
        val (_, pub) = ensureKeyPair()
        return Base64.getEncoder().encodeToString(pub.encoded)
    }

    override fun createSignature(): Signature {
        val (priv, _) = ensureKeyPair()
        return Signature.getInstance(ALGORITHM).apply {
            initSign(priv)
        }
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "botstudio-a2ui-p256"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALGORITHM = "SHA256withECDSA"
    }
}

/** Pure-JVM P-256 key backend for deterministic unit testing. */
class SoftwareDeviceKeyBackend(
    override val keyId: String = "test-p256-key",
    private val keyPair: KeyPair = E2eeCrypto.generateP256KeyPair(),
) : DeviceKeyBackend {
    override fun publicKeySpkiB64(): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    override fun createSignature(): Signature =
        Signature.getInstance(AndroidKeyStoreDeviceKeyBackend.ALGORITHM).apply {
            initSign(keyPair.private)
        }
}

/**
 * Signs A2UI CAS approval payloads (`${approval_id}|${action_digest_sha256}|${workspace_real_path}|${expires_at}|${decision}`)
 * using ECDSA P-256 (`SHA256withECDSA` ASN.1 DER) and enforces Fail-Closed biometric verification.
 */
class A2uiBiometricSigner(
    private val keyBackend: DeviceKeyBackend,
    private val biometricDelegate: BiometricPromptDelegate,
    private val clock: () -> Long = System::currentTimeMillis,
    private val requireBiometricForLow: Boolean = false,
) {
    sealed interface SignResult {
        data class Signed(val proof: SignedApprovalProof, val canonicalString: String) : SignResult
        data class Rejected(val code: String, val message: String) : SignResult
    }

    fun requiresBiometric(request: A2uiApprovalRequest, decision: ApprovalDecision): Boolean {
        if (decision != ApprovalDecision.Approve) return false
        val risk = request.riskLevel.trim().lowercase(Locale.ROOT)
        return when (risk) {
            "low", "read" -> requireBiometricForLow
            "medium", "high", "critical", "danger", "confirm" -> true
            else -> true // Fail-closed for any unknown/empty risk level.
        }
    }

    suspend fun sign(
        request: A2uiApprovalRequest,
        decision: ApprovalDecision,
        deviceId: String,
        clientMutationId: String = UuidV7.generate(clock()),
    ): SignResult {
        if (deviceId.isBlank()) {
            return SignResult.Rejected("APPROVAL_KEY_UNBOUND", "Device ID is not bound.")
        }
        val normalizedMutationId = UuidV7.normalize(clientMutationId)
            ?: return SignResult.Rejected("INVALID_MUTATION_ID", "client_mutation_id must be a valid UUIDv7.")
        if (clock() >= request.expiresAt) {
            return SignResult.Rejected("APPROVAL_EXPIRED", "Approval request has expired.")
        }

        val decisionWire = when (decision) {
            ApprovalDecision.Approve -> "approve"
            ApprovalDecision.Deny -> "deny"
        }
        val canonical = try {
            ApprovalCanonical.build(
                approvalId = request.approvalId,
                actionDigestSha256 = request.actionDigestSha256,
                workspaceRealPath = request.workspaceRealPath,
                expiresAt = request.expiresAt,
                decision = decisionWire,
            )
        } catch (e: IllegalArgumentException) {
            return SignResult.Rejected("APPROVAL_CAS_MISMATCH", e.message ?: "Invalid approval CAS fields.")
        }

        val initialSignature = try {
            keyBackend.createSignature()
        } catch (e: Exception) {
            return SignResult.Rejected(
                "KEYSTORE_UNAVAILABLE",
                e.message ?: "Device signing key is unavailable or locked.",
            )
        }

        val authorizedSignature = if (requiresBiometric(request, decision)) {
            when (val outcome = biometricDelegate.authenticate(initialSignature, request)) {
                is BiometricPromptDelegate.AuthOutcome.Authenticated -> outcome.signature
                BiometricPromptDelegate.AuthOutcome.Cancelled ->
                    return SignResult.Rejected("BIOMETRIC_CANCELLED", "Biometric confirmation was cancelled.")
                is BiometricPromptDelegate.AuthOutcome.Unavailable ->
                    return SignResult.Rejected("BIOMETRIC_UNAVAILABLE", outcome.reason)
                is BiometricPromptDelegate.AuthOutcome.Error ->
                    return SignResult.Rejected("BIOMETRIC_ERROR", "${outcome.code}: ${outcome.message}")
            }
        } else {
            initialSignature
        }

        return try {
            authorizedSignature.update(canonical.toByteArray(Charsets.UTF_8))
            val derSig = authorizedSignature.sign()
            val sigB64 = Base64.getEncoder().encodeToString(derSig)
            SignResult.Signed(
                proof = SignedApprovalProof(
                    deviceId = deviceId,
                    signatureB64 = sigB64,
                    clientMutationId = normalizedMutationId,
                    keyId = keyBackend.keyId,
                    algorithm = AndroidKeyStoreDeviceKeyBackend.ALGORITHM,
                ),
                canonicalString = canonical,
            )
        } catch (e: Exception) {
            SignResult.Rejected("APPROVAL_SIGN_FAILED", e.message ?: "Failed to sign approval payload.")
        }
    }
}
