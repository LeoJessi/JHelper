package top.jessi.jhelper.file.install

import android.content.Context
import org.json.JSONObject

/** 仅保存可持久化的会话元数据，不序列化系统确认 Intent。调用方需持有 AppInstaller 的锁。 */
internal object InstallSessionStore {
    private const val PREFS = "jhelper_install_sessions"
    private const val PREFIX = "session_"

    data class Entry(
        val sessionId: Int,
        val token: String,
        val silent: Boolean,
        val result: AppInstaller.Result,
        val confirmationFinished: Boolean = false
    )

    fun get(context: Context, sessionId: Int): Entry? {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREFIX + sessionId, null) ?: return null
        return decode(value)
    }

    fun list(context: Context): List<Entry> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.entries
            .filter { it.key.startsWith(PREFIX) }
            .mapNotNull { (it.value as? String)?.let(::decode) }
            .sortedBy { it.sessionId }

    fun put(context: Context, entry: Entry): Boolean {
        val value = JSONObject().apply {
            put("sessionId", entry.sessionId)
            put("token", entry.token)
            put("silent", entry.silent)
            put("confirmationFinished", entry.confirmationFinished)
            put("status", entry.result.status.name)
            entry.result.message?.let { put("message", it) }
            entry.result.systemStatus?.let { put("systemStatus", it) }
        }.toString()
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREFIX + entry.sessionId, value).commit()
    }

    fun remove(context: Context, sessionId: Int): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(PREFIX + sessionId).commit()

    private fun decode(value: String): Entry? = try {
        val json = JSONObject(value)
        val id = json.getInt("sessionId")
        Entry(
            id, json.getString("token"), json.getBoolean("silent"),
            AppInstaller.Result(
                status = AppInstaller.Status.valueOf(json.getString("status")),
                message = if (json.has("message")) json.getString("message") else null,
                sessionId = id,
                systemStatus = if (json.has("systemStatus")) json.getInt("systemStatus") else null
            ),
            json.optBoolean("confirmationFinished", false)
        )
    } catch (_: Exception) {
        null
    }
}
