package `is`.xyz.mpv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * On-device resume store for Continue Watching (v1.1).
 *
 * No database: entries live as a JSON array in SharedPreferences file
 * "partyplayer_resume", key "entries". Newest first, capped at 20.
 *
 * CONTRACT (another agent calls this — do not change the signatures):
 * - `path` is the exact string handed to MainScreenFragment.playFile():
 *   a `content://` MediaStore URI for library videos, a file path otherwise.
 * - `position` and `duration` are SECONDS (mpv time-pos units).
 * - [load] returns newest first, only entries with position > 0 and
 *   position < duration (finished / never-started entries are dropped).
 */
object ResumeStore {
    data class ResumeEntry(val path: String, val position: Int, val duration: Int, val updatedAt: Long)

    private const val PREFS_NAME = "partyplayer_resume"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 20

    fun save(context: Context, path: String, position: Int, duration: Int) {
        val entries = load(context).toMutableList()
        entries.removeAll { it.path == path }
        // Only resumable positions are worth keeping; the rest just remove the old entry.
        if (position > 0 && position < duration)
            entries.add(0, ResumeEntry(path, position, duration, System.currentTimeMillis()))
        persist(context, entries.take(MAX_ENTRIES))
    }

    /** Newest first; only entries with position > 0 and position < duration. */
    fun load(context: Context): List<ResumeEntry> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<ResumeEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val entry = ResumeEntry(
                    o.getString("path"),
                    o.getInt("position"),
                    o.getInt("duration"),
                    o.optLong("updatedAt", 0L)
                )
                if (entry.position > 0 && entry.position < entry.duration)
                    out.add(entry)
            }
            out
        } catch (e: Exception) {
            // Corrupt JSON must never crash the home screen; start fresh.
            emptyList()
        }
    }

    fun remove(context: Context, path: String) {
        persist(context, load(context).filter { it.path != path })
    }

    private fun persist(context: Context, entries: List<ResumeEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().apply {
                put("path", e.path)
                put("position", e.position)
                put("duration", e.duration)
                put("updatedAt", e.updatedAt)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_ENTRIES, arr.toString()).apply()
    }
}
