package tv.own.owntv

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.util.CrashRecorder

/**
 * Mitsflix: when the app went down last time, its crash report (the stack trace OwnTV already keeps,
 * the version and the device) is sent to Mitsflix on the next start, once per crash, with the line's
 * username so it's clear whose it was. Customers can't be expected to export an error log from a TV.
 */
object MitsflixCrashReport {
    private const val URL_CRASH = "https://mitsflix.com/api/crash"
    private const val PREFS = "mitsflix_crash"
    private const val SENT = "sent_hash"

    suspend fun sendIfCrashed(context: Context) = withContext(Dispatchers.IO) {
        runCatching {
            val trace = CrashRecorder.read(context) ?: return@runCatching
            val hash = trace.hashCode().toString()
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(SENT, null) == hash) return@runCatching
            val user = runCatching {
                GlobalContext.get().get<SourceDao>().getAllOnce()
                    .firstOrNull { s -> listOf("126762.xyz", "1050263.xyz", "8899987.xyz").any { s.url.lowercase().contains(it) } }?.username
            }.getOrNull().orEmpty()
            val body = JSONObject().put("trace", trace.take(30_000)).put("version", BuildConfig.VERSION_NAME).put("user", user)
            val conn = (URL(URL_CRASH).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 15_000; readTimeout = 20_000; doOutput = true
                setRequestProperty("content-type", "application/json")
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                if (conn.responseCode == 200) prefs.edit().putString(SENT, hash).apply()
            } finally { conn.disconnect() }
        }
    }
}
