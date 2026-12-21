package com.glintlab.grossassist

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.glintlab.grosscam.core.TableLayout
import com.glintlab.grosscam.core.assist.CloudModel

/** Plain settings (nothing secret). */
class Prefs(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("assist", Context.MODE_PRIVATE)

    var project: String get() = p.getString("project", "").orEmpty(); set(v) = p.edit().putString("project", v).apply()
    var operator: String get() = p.getString("operator", "").orEmpty(); set(v) = p.edit().putString("operator", v).apply()
    /** How long the mic stays open after each question (Misa: 30-60 s). */
    var micWindowSec: Int get() = p.getInt("micWindow", 45); set(v) = p.edit().putInt("micWindow", v.coerceIn(30, 60)).apply()
    var endpoint: String get() = p.getString("endpoint", CloudModel.DEFAULT_ENDPOINT)!!; set(v) = p.edit().putString("endpoint", v).apply()
    var cloudEnabled: Boolean get() = p.getBoolean("cloud", true); set(v) = p.edit().putBoolean("cloud", v).apply()
    var zoom: Float get() = p.getFloat("zoom", 2f); set(v) = p.edit().putFloat("zoom", v).apply()
    /** Lab shared drive > "Grossing-Accessioning Images" */
    var rootFolderId: String get() = p.getString("root", "1JPcfZ8YGP9qNB8yVvB0U_0oGhTU7LZgv")!!; set(v) = p.edit().putString("root", v).apply()
    /** Lab shared drive > sample lists (read only) */
    var listsFolderId: String get() = p.getString("lists", "17itc0KuyfmCuIUQIPwROPCUthoUq2_io")!!; set(v) = p.edit().putString("lists", v).apply()
    var layoutJson: String get() = p.getString("layout", TableLayout().toJson())!!; set(v) = p.edit().putString("layout", v).apply()
    fun layout(): TableLayout = runCatching { TableLayout.fromJson(layoutJson) }.getOrElse { TableLayout() }
}

/**
 * The station's Bedrock device token, encrypted at rest with a key held in the Android Keystore.
 * Entered once on the phone (Settings > Device token); never in code, the repo, logs or chat.
 */
class TokenStore(context: Context) {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context, "assist_secret",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    fun get(): String? = prefs.getString("deviceToken", null)
    fun set(token: String) = prefs.edit().putString("deviceToken", token.trim()).apply()
    fun clear() = prefs.edit().remove("deviceToken").apply()
    fun isSet() = !get().isNullOrBlank()
}
