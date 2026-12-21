package com.glintlab.grossassist

import android.app.Activity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.IOException

/**
 * Google sign-in for Drive + Sheets on the phone itself (no server, no API key).
 * The OAuth client is the Android client in Google Cloud project glint-grosscam,
 * matched by package name (com.glintlab.grossassist) + signing-key SHA-1.
 */
class GoogleAuth(private val activity: Activity) {
    class NeedsSignIn : IOException("Not signed in to Google. Tap Sign in.")

    private val client = Identity.getAuthorizationClient(activity)
    private val request = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(
            Scope("https://www.googleapis.com/auth/drive"),
            Scope("https://www.googleapis.com/auth/spreadsheets"),
        )).build()

    @Volatile private var token: String? = null
    @Volatile private var tokenAt = 0L

    /** Interactive: shows the account chooser / consent screen when needed. Main thread. */
    fun signIn(launcher: ActivityResultLauncher<IntentSenderRequest>, done: (Boolean, String?) -> Unit) {
        client.authorize(request)
            .addOnSuccessListener { r ->
                val pi = r.pendingIntent
                if (r.hasResolution() && pi != null) launcher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                else { remember(r); done(true, null) }
            }
            .addOnFailureListener { done(false, it.message) }
    }

    /** Call from the launcher's result callback. */
    /** null when signed in, otherwise why not (shown on screen). */
    fun onSignInResult(resultCode: Int, data: android.content.Intent?): String? {
        if (data == null) return if (resultCode == Activity.RESULT_CANCELED) "the Google screen was closed before finishing" else "no answer from Google (code $resultCode)"
        return runCatching { remember(client.getAuthorizationResultFromIntent(data)); if (token != null) null else "Google returned no access" }
            .getOrElse { e -> (e as? com.google.android.gms.common.api.ApiException)?.let { "Google error ${it.statusCode}: ${it.message}" } ?: e.message }
    }

    private fun remember(r: AuthorizationResult) { token = r.accessToken; tokenAt = System.currentTimeMillis() }

    /** Blocking; background threads only. Silently refreshes the token (they last ~1 h). */
    fun accessToken(): String {
        val t = token
        if (t != null && System.currentTimeMillis() - tokenAt < 45 * 60_000) return t
        val r = Tasks.await(client.authorize(request))
        if (r.hasResolution() || r.accessToken == null) throw NeedsSignIn()
        remember(r)
        return r.accessToken!!
    }
}
