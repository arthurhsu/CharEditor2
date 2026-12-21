package com.resomi.chareditor.data.drive

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

sealed interface DriveTokenResult {
    data class Token(
        val accessToken: String,
    ) : DriveTokenResult

    data class NeedsConsent(
        val intentSender: IntentSender,
    ) : DriveTokenResult

    data class Error(
        val message: String,
    ) : DriveTokenResult
}

interface DriveTokenProvider {
    suspend fun acquireAccessToken(allowConsentIntent: Boolean): DriveTokenResult

    fun extractTokenFromConsentResult(data: Intent?): String?
}

/**
 * Google Identity Services `AuthorizationClient` provider scoped strictly to non-sensitive
 * `https://www.googleapis.com/auth/drive.file` (`DriveScopes.DRIVE_FILE`).
 */
class GmsDriveTokenProvider(
    context: Context,
) : DriveTokenProvider {
    private val appContext = context.applicationContext
    private val authClient = Identity.getAuthorizationClient(appContext)

    override suspend fun acquireAccessToken(allowConsentIntent: Boolean): DriveTokenResult =
        suspendCancellableCoroutine { cont ->
            val request =
                AuthorizationRequest
                    .builder()
                    .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
                    .build()
            authClient
                .authorize(request)
                .addOnSuccessListener { result ->
                    if (!cont.isActive) return@addOnSuccessListener
                    val pending = result.pendingIntent
                    val token = result.accessToken
                    when {
                        result.hasResolution() && pending != null -> {
                            if (allowConsentIntent) {
                                cont.resume(DriveTokenResult.NeedsConsent(pending.intentSender))
                            } else {
                                cont.resume(DriveTokenResult.Error("Google Drive authorization required"))
                            }
                        }
                        !token.isNullOrBlank() -> cont.resume(DriveTokenResult.Token(token))
                        else -> cont.resume(DriveTokenResult.Error("Google Drive returned no access token"))
                    }
                }.addOnFailureListener { err ->
                    if (!cont.isActive) return@addOnFailureListener
                    cont.resume(DriveTokenResult.Error(err.message ?: "Google Drive authorization failed"))
                }.addOnCanceledListener {
                    if (!cont.isActive) return@addOnCanceledListener
                    cont.resume(DriveTokenResult.Error("Google Drive authorization cancelled"))
                }
        }

    override fun extractTokenFromConsentResult(data: Intent?): String? {
        if (data == null) return null
        return try {
            authClient.getAuthorizationResultFromIntent(data).accessToken?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    }
}
