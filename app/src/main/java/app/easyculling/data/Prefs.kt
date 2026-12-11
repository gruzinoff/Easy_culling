package app.easyculling.data

import android.content.Context
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** User preferences, observable from Compose. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    // ---- settings screen ----
    /** Double-tap zoom, as a multiple of the fit-to-screen size. */
    var doubleTapZoom by mutableIntStateOf(sp.getInt("doubleTapZoom", 3))
        private set
    var autoAdvance by mutableStateOf(sp.getBoolean("autoAdvance", false))
        private set
    var gridColumns by mutableIntStateOf(sp.getInt("gridColumns", 3))
        private set
    var haptics by mutableStateOf(sp.getBoolean("haptics", true))
        private set
    /** Column count of the Add photos browser (the gallery uses [gridColumns]). */
    var pickerColumns by mutableIntStateOf(sp.getInt("pickerColumns", 3))
        private set
    /** Add photos browser: newest photos first (default) or oldest first. */
    var pickerNewestFirst by mutableStateOf(sp.getBoolean("pickerNewestFirst", true))
        private set

    /** Default folder for culled photos (null until chosen). */
    var culledFolder by mutableStateOf(sp.getString("culledFolder", null))
        private set
    /** The one-time "choose your culled folder" question was answered or skipped. */
    var culledFolderAsked by mutableStateOf(sp.getBoolean("culledFolderAsked", false))
        private set
    var keepersThreshold by mutableIntStateOf(sp.getInt("keepersThreshold", 3))
        private set

    // ---- custom labels used before (suggestions), name -> last used time ----
    private val recent: MutableMap<String, Long> = runCatching {
        val o = org.json.JSONObject(sp.getString("recentLabels", "{}")!!)
        o.keys().asSequence().associateWith { o.getLong(it) }.toMutableMap()
    }.getOrDefault(mutableMapOf())
    /** Bumped whenever [recentLabels] changes, so Compose re-reads it. */
    var recentVersion by mutableIntStateOf(0)
        private set

    /** Labels used in any session, most recently used first. */
    fun recentLabels(): List<String> {
        @Suppress("UNUSED_VARIABLE") val v = recentVersion
        return recent.entries.sortedByDescending { it.value }.map { it.key }
    }

    fun touchLabels(names: Collection<String>) {
        val now = System.currentTimeMillis()
        names.map { it.trim() }.filter { it.isNotEmpty() }.forEach { recent[it] = now }
        sp.edit().putString("recentLabels", org.json.JSONObject(recent.mapValues { it.value }).toString()).apply()
        recentVersion++
    }

    // ---- remembered UI state ----
    var controlsVisible by mutableStateOf(sp.getBoolean("controlsVisible", true))
        private set
    var lastMoveDir by mutableStateOf(
        sp.getString("lastMoveDir", null)
            ?: (Environment.getExternalStorageDirectory().path + "/" + Environment.DIRECTORY_PICTURES),
    )
        private set

    fun updateDoubleTapZoom(v: Int) { doubleTapZoom = v; sp.edit().putInt("doubleTapZoom", v).apply() }
    fun updateAutoAdvance(v: Boolean) { autoAdvance = v; sp.edit().putBoolean("autoAdvance", v).apply() }
    fun updateGridColumns(v: Int) { gridColumns = v; sp.edit().putInt("gridColumns", v).apply() }
    fun updateHaptics(v: Boolean) { haptics = v; sp.edit().putBoolean("haptics", v).apply() }
    fun updatePickerColumns(v: Int) { pickerColumns = v; sp.edit().putInt("pickerColumns", v).apply() }
    fun updatePickerNewestFirst(v: Boolean) { pickerNewestFirst = v; sp.edit().putBoolean("pickerNewestFirst", v).apply() }
    fun updateCulledFolder(v: String?) {
        culledFolder = v
        culledFolderAsked = true
        sp.edit().putString("culledFolder", v).putBoolean("culledFolderAsked", true).apply()
    }
    fun markCulledFolderAsked() { culledFolderAsked = true; sp.edit().putBoolean("culledFolderAsked", true).apply() }
    fun updateKeepersThreshold(v: Int) { keepersThreshold = v; sp.edit().putInt("keepersThreshold", v).apply() }
    fun updateControlsVisible(v: Boolean) { controlsVisible = v; sp.edit().putBoolean("controlsVisible", v).apply() }
    fun updateLastMoveDir(v: String) { lastMoveDir = v; sp.edit().putString("lastMoveDir", v).apply() }

    companion object {
        val ZOOM_CHOICES = listOf(2, 3, 4, 5)
        val GRID_CHOICES = listOf(2, 3, 4, 5, 6)
    }
}
