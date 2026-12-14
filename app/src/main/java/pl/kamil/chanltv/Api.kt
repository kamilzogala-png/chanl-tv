package pl.kamil.chanltv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

const val API_BASE = "https://chanl-web-live.vercel.app"

class AuthError(msg: String) : IOException(msg)

data class Channel(val id: String, val num: Int, val name: String)

data class Entry(
    val s: Long, val e: Long, val kind: String, val label: String, val id: String,
    val type: String, val show: String?, val season: Int, val episode: Int, val title: String?,
)

data class Source(
    val key: String, val ext: String?, val codec: String?, val languages: List<String>,
    val pick: Boolean, val cached: Boolean, val direct: Boolean, val foreign: Boolean,
    val quality: Int, val sizeBytes: Long, val release: String,
)

data class Sub(val url: String, val lang: String)

/** Talks to the chanl-web-live proxy on Vercel. The chanl session is stored only on this device. */
class Api(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("chanl", Context.MODE_PRIVATE)
    @Volatile private var session: JSONObject? =
        prefs.getString("session", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    val loggedIn: Boolean get() = session != null

    fun logout() {
        session = null
        prefs.edit().remove("session").apply()
    }

    private fun saveSession(s: JSONObject) {
        session = s
        prefs.edit().putString("session", s.toString()).apply()
    }

    private fun post(body: JSONObject): JSONObject {
        val c = URL("$API_BASE/api/chanl").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
            val j = runCatching { JSONObject(text) }.getOrElse { JSONObject().put("error", "Błąd serwera ($code)") }
            if (j.has("session")) saveSession(j.getJSONObject("session"))
            if (code == 401) {
                logout()
                throw AuthError(j.optString("error", "Zaloguj się ponownie"))
            }
            if (code !in 200..299) throw IOException(j.optString("error", "Błąd $code"))
            return j
        } finally {
            c.disconnect()
        }
    }

    fun login(email: String, password: String) {
        post(JSONObject().put("op", "login").put("email", email).put("password", password))
    }

    private fun call(op: String, channelId: String?, args: JSONArray?): Any? {
        val body = JSONObject().put("op", op).put("session", session)
        if (channelId != null) body.put("channelId", channelId)
        if (args != null) body.put("args", args)
        return post(body).opt("data")
    }

    fun channels(): List<Channel> {
        val arr = call("channels", null, null) as? JSONArray ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Channel(o.getString("id"), o.optInt("num"), o.optString("name"))
        }
    }

    fun guide(ch: Channel): List<Entry> {
        val data = call("weekGuide", ch.id, JSONArray().put(ch.id)) as? JSONObject ?: return emptyList()
        val arr = data.optJSONArray("entries") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val s = parseTime(o.optString("start")) ?: return@mapNotNull null
            val e = parseTime(o.optString("end")) ?: return@mapNotNull null
            Entry(
                s, e, o.optString("kind", "program"), o.optString("label"), o.optString("id"),
                o.optString("type", "series"), o.optString("show").ifBlank { null },
                o.optInt("season"), o.optInt("episode"), o.optString("title").ifBlank { null },
            )
        }.sortedBy { it.s }
    }

    fun sources(ch: Channel, e: Entry, fresh: Boolean): List<Source> {
        val data = call("sourcesFor", ch.id, JSONArray().put(ch.id).put(e.type).put(e.id).put(fresh)) as? JSONObject
            ?: return emptyList()
        val arr = data.optJSONArray("sources") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val langs = o.optJSONArray("languages")?.let { l -> (0 until l.length()).map { l.getString(it) } } ?: emptyList()
            Source(
                o.getString("key"), o.optString("ext").ifBlank { null }, o.optString("codec").ifBlank { null }, langs,
                o.optBoolean("pick"), o.opt("cached") != false, o.optBoolean("direct", true), o.optBoolean("foreign"),
                o.optInt("quality"), o.optLong("sizeBytes"), o.optString("release"),
            )
        }
    }

    /** Returns a playable URL, or null when chanl refuses this source (e.g. links that hold a key). */
    fun link(ch: Channel, e: Entry, s: Source): String? {
        val data = call("previewLink", ch.id, JSONArray().put(ch.id).put(e.type).put(e.id).put(s.key)) as? JSONObject
        return data?.optString("url")?.ifBlank { null }
    }

    fun subtitles(e: Entry): List<Sub> {
        val c = URL("https://opensubtitles-v3.strem.io/subtitles/${e.type}/${e.id}.json").openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8000
            c.readTimeout = 10000
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val arr = j.optJSONArray("subtitles") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val url = o.optString("url")
                if (url.isBlank()) null else Sub(url, o.optString("lang"))
            }
        } catch (ex: Exception) {
            emptyList()
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        fun parseTime(s: String): Long? = runCatching {
            synchronized(fmt) { fmt.parse(s.substring(0, 19))!!.time }
        }.getOrNull()
    }
}
