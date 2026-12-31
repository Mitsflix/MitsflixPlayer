package tv.own.owntv

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.backup.UserDataResolver
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.SourceEntity

/**
 * Mitsflix: favourites saved to the customer's Mitsflix line, so they come back on any device. Customers
 * lost their favourites after moving a stick to another TV, and a reinstall or a new Fire Stick starts
 * empty too.
 *
 * Each Mitsflix playlist (one of our server addresses, with a username) keeps its favourites on our
 * server under that line, one list per profile name, as the same stable records a backup file uses
 * (channel id from the provider, falling back to the channel's name).
 *
 * - **Restore** on every start: the saved favourites are added back. A favourite deliberately removed on
 *   this device stays removed (the device remembers removals), and favourites for channels that
 *   haven't loaded yet wait and attach after the next playlist refresh.
 * - **Save** whenever the app goes to the background (Home button, TV off) and after a restore, but
 *   only when the device has favourites for that playlist: an empty device never wipes the saved copy.
 */
object MitsflixFavourites {
    private const val API = "https://mitsflix.com/api/fav/"
    private val HOSTS = listOf("126762.xyz", "1050263.xyz", "8899987.xyz")
    private const val KIND = "fav"
    private val lock = Mutex()

    private fun ours(s: SourceEntity) =
        !s.username.isNullOrBlank() && !s.password.isNullOrBlank() && HOSTS.any { s.url.lowercase().contains(it) }

    suspend fun restore(@Suppress("UNUSED_PARAMETER") context: Context) = lock.withLock {
        runCatching {
            val koin = GlobalContext.get()
            val sources = koin.get<SourceDao>().getAllOnce().filter(::ours)
            if (sources.isEmpty()) return@runCatching
            val profiles = koin.get<ProfileDao>().getAllOnce()
            val resolver = koin.get<UserDataResolver>()
            val incoming = JSONArray()
            for (source in sources) {
                val data = call("load", source, null)?.optJSONObject("data")?.optJSONObject("profiles") ?: continue
                val names = data.keys().asSequence().toList()
                for (profile in profiles) {
                    // Same profile name on both devices; with one profile here, the saved list with the most.
                    val key = names.firstOrNull { it.equals(profile.name, ignoreCase = true) }
                        ?: names.takeIf { profiles.size == 1 }?.maxByOrNull { data.optJSONArray(it)?.length() ?: 0 }
                        ?: continue
                    val list = data.optJSONArray(key) ?: continue
                    for (i in 0 until list.length()) {
                        val r = list.optJSONObject(i) ?: continue
                        incoming.put(JSONObject(r.toString()).put("src", source.id).put("p", profile.id).put("kind", KIND))
                    }
                }
            }
            if (incoming.length() > 0) resolver.importAll(incoming)
        }
        saveLocked()
    }

    suspend fun save(@Suppress("UNUSED_PARAMETER") context: Context) = lock.withLock { saveLocked() }

    private suspend fun saveLocked() {
        runCatching {
            val koin = GlobalContext.get()
            val sources = koin.get<SourceDao>().getAllOnce().filter(::ours)
            if (sources.isEmpty()) return
            val names = koin.get<ProfileDao>().getAllOnce().associate { it.id to it.name }
            val all = koin.get<UserDataResolver>().exportAll(setOf(KIND))
            for (source in sources) {
                val byProfile = JSONObject()
                var count = 0
                for (i in 0 until all.length()) {
                    val r = all.optJSONObject(i) ?: continue
                    if (r.optLong("src", -1) != source.id) continue
                    val name = names[r.optLong("p", -1)] ?: continue
                    // Device-specific numbers are left out; the record is found again by provider id or name.
                    val clean = JSONObject(r.toString()).apply { remove("src"); remove("p"); remove("oid") }
                    (byProfile.optJSONArray(name) ?: JSONArray().also { byProfile.put(name, it) }).put(clean)
                    count++
                }
                if (count > 0) call("save", source, JSONObject().put("profiles", byProfile))
            }
        }
    }

    private suspend fun call(action: String, source: SourceEntity, data: JSONObject?): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("u", source.username).put("p", source.password).apply { if (data != null) put("data", data) }
            val conn = (URL(API + action).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 15_000; readTimeout = 20_000; doOutput = true
                setRequestProperty("content-type", "application/json")
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                if (conn.responseCode != 200) return@runCatching null
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            } finally { conn.disconnect() }
        }.getOrNull()
    }
}
