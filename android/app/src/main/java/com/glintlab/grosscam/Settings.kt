package com.glintlab.grosscam

import android.content.SharedPreferences
import com.glintlab.grosscam.core.TableLayout

class Settings(private val p: SharedPreferences) {
    var project: String get() = p.getString("project", "").orEmpty(); set(v) = p.edit().putString("project", v).apply()
    var operator: String get() = p.getString("operator", "").orEmpty(); set(v) = p.edit().putString("operator", v).apply()
    /** Lab shared drive > "Grossing-Accessioning Images" */
    var rootFolderId: String get() = p.getString("root", "1JPcfZ8YGP9qNB8yVvB0U_0oGhTU7LZgv")!!; set(v) = p.edit().putString("root", v).apply()
    /** Lab shared drive > sample lists */
    var listsFolderId: String get() = p.getString("lists", "17itc0KuyfmCuIUQIPwROPCUthoUq2_io")!!; set(v) = p.edit().putString("lists", v).apply()
    var grossingTab: String get() = p.getString("grossingTab", "Grossing")!!; set(v) = p.edit().putString("grossingTab", v).apply()
    var zoom: Float get() = p.getFloat("zoom", 3f); set(v) = p.edit().putFloat("zoom", v).apply()
    var layoutJson: String get() = p.getString("layout", TableLayout().toJson())!!; set(v) = p.edit().putString("layout", v).apply()
    var testMode: Boolean get() = p.getBoolean("testMode", false); set(v) = p.edit().putBoolean("testMode", v).apply()
    var testIds: String get() = p.getString("testIds", "12345").orEmpty(); set(v) = p.edit().putString("testIds", v).apply()
    fun layout(): TableLayout = runCatching { TableLayout.fromJson(layoutJson) }.getOrElse { TableLayout() }
}
