package com.wangzan101.mika.botstudio

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import java.security.Signature
import kotlin.coroutines.resume

/** Tracks the foreground [FragmentActivity] via [Application.ActivityLifecycleCallbacks] without modifying `MainActivity`. */
class BotStudioActivityTracker(app: Application) {
    @Volatile
    private var currentRef = WeakReference<FragmentActivity?>(null)

    init {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (activity is FragmentActivity) {
                    currentRef = WeakReference(activity)
                }
            }

            override fun onActivityPaused(activity: Activity) {
                if (currentRef.get() === activity) {
                    currentRef = WeakReference(null)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is FragmentActivity) {
                    currentRef = WeakReference(activity)
                }
            }

            override fun onActivityStarted(activity: Activity) {
                if (activity is FragmentActivity) {
                    currentRef = WeakReference(activity)
                }
            }

            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (currentRef.get() === activity) {
                    currentRef = WeakReference(null)
                }
            }
        })
    }

    fun currentFragmentActivity(): FragmentActivity? = currentRef.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
}

/**
 * `botStudio`-only `BiometricPrompt.CryptoObject` delegate.
 * Kept under `app/src/botStudio/` because `androidx.biometric` and `androidx.fragment`
 * are `botStudioImplementation`-only dependencies.
 * Fails closed whenever [activityProvider] returns null or biometric strong auth is unavailable.
 */
class AndroidBiometricPromptDelegate(
    private val activityProvider: () -> FragmentActivity?,
    private val negativeButtonLabel: String = "Cancel",
) : BiometricPromptDelegate {
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    override suspend fun authenticate(
        signature: Signature,
        request: A2uiApprovalRequest,
    ): BiometricPromptDelegate.AuthOutcome {
        val activity = activityProvider()
            ?: return BiometricPromptDelegate.AuthOutcome.Unavailable("No active FragmentActivity for BiometricPrompt")
        if (activity.isFinishing || activity.isDestroyed) {
            return BiometricPromptDelegate.AuthOutcome.Unavailable("Activity is finishing or destroyed")
        }

        val status = BiometricManager.from(activity)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        if (status != BiometricManager.BIOMETRIC_SUCCESS) {
            return BiometricPromptDelegate.AuthOutcome.Unavailable("BIOMETRIC_STRONG unavailable (status=$status)")
        }

        return suspendCancellableCoroutine { cont ->
            val promptInfo = BiometricPrompt.PromptInfo.Builder()
                .setTitle(request.title.ifBlank { "Approve Action" })
                .setSubtitle(request.summary.take(140).ifBlank { "Confirm with biometrics" })
                .setNegativeButtonText(negativeButtonLabel)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build()

            val executor = ContextCompat.getMainExecutor(activity)
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val sig = result.cryptoObject?.signature
                    if (cont.isActive) {
                        if (sig != null) {
                            cont.resume(BiometricPromptDelegate.AuthOutcome.Authenticated(sig))
                        } else {
                            cont.resume(BiometricPromptDelegate.AuthOutcome.Unavailable("CryptoObject signature missing"))
                        }
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (!cont.isActive) return
                    val cancelled = errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_CANCELED
                    if (cancelled) {
                        cont.resume(BiometricPromptDelegate.AuthOutcome.Cancelled)
                    } else {
                        cont.resume(BiometricPromptDelegate.AuthOutcome.Error(errorCode, errString.toString()))
                    }
                }

                override fun onAuthenticationFailed() {
                    // BiometricPrompt handles retry internally until lockout/cancel.
                }
            }

            var prompt: BiometricPrompt? = null
            cont.invokeOnCancellation {
                mainHandler.post { runCatching { prompt?.cancelAuthentication() } }
            }

            mainHandler.post {
                if (!cont.isActive) return@post
                if (activity.isFinishing || activity.isDestroyed) {
                    cont.resume(BiometricPromptDelegate.AuthOutcome.Unavailable("Activity closed before prompt"))
                    return@post
                }
                try {
                    val created = BiometricPrompt(activity, executor, callback)
                    prompt = created
                    created.authenticate(promptInfo, BiometricPrompt.CryptoObject(signature))
                } catch (e: Exception) {
                    if (cont.isActive) {
                        cont.resume(
                            BiometricPromptDelegate.AuthOutcome.Unavailable(
                                e.message ?: "Failed to launch BiometricPrompt",
                            ),
                        )
                    }
                }
            }
        }
    }
}
