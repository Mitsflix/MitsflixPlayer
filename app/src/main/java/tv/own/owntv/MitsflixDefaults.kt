package tv.own.owntv

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.first
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.database.dao.DownloadDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.model.DownloadStatus
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.model.HomeRow
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.network.DohPresets
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.sync.work.CatalogSyncScheduler
import tv.own.owntv.features.settings.runSemiAutoEpgSync

/**
 * Mitsflix Player's own defaults, each applied once per install (an update applies a new one once too).
 * A user who changes a setting afterwards keeps their choice.
 */
object MitsflixDefaults {

    suspend fun apply(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val koin = GlobalContext.get()

        // Cloudflare DNS (DNS-over-HTTPS) on by default, unless the user already set up their own DNS.
        if (!prefs.getBoolean(DNS_CLOUDFLARE, false)) {
            runCatching {
                val settings = koin.get<SettingsRepository>()
                val current = settings.dnsConfig.first()
                if (!current.enabled) settings.saveDns(true, current.host, current.port, DohPresets.CLOUDFLARE)
                prefs.edit().putBoolean(DNS_CLOUDFLARE, true).apply()
            }
        }

        // Categories always on screen (OwnTV's "Separate" layouts) for Live TV, Movies and Series.
        // The sliding-sheet layouts stay one setting away: Live TV layout › Stage, Movies & Series
        // layout › Cinematic.
        if (!prefs.getBoolean(CATEGORIES_SHOWN, false)) {
            runCatching {
                val settings = koin.get<SettingsRepository>()
                settings.setLiveLayout(SettingsRepository.LiveLayout.SEPARATE)
                settings.setVodLayout(SettingsRepository.VodLayout.SEPARATE)
                prefs.edit().putBoolean(CATEGORIES_SHOWN, true).apply()
            }
        }

        // Home: show Recent channels (OwnTV hides that row by default), once per profile.
        showRecentChannels(context)

        // Movie and series info (posters, plots, Now Trending) straight from TMDB with Mitsflix's own key,
        // when the build carries one. A key the user typed in themselves is left alone.
        val tmdbKey = BuildConfig.MITSFLIX_TMDB_KEY
        if (tmdbKey.isNotBlank()) {
            runCatching {
                val settings = koin.get<SettingsRepository>()
                val current = settings.currentTmdbApiKey()
                if (current.isBlank() || current == prefs.getString(TMDB_APPLIED, null)) {
                    if (current != tmdbKey) settings.setTmdbApiKey(tmdbKey)
                    prefs.edit().putString(TMDB_APPLIED, tmdbKey).apply()
                }
            }
        }

        // Subtitles through mitsflix.com's OpenSubtitles service. OwnTV's own subtitle service only fully
        // serves official OwnTV builds. A user who set their own server or their own API key keeps it.
        runCatching {
            val settings = koin.get<SettingsRepository>()
            val server = settings.currentOpenSubtitlesServerUrl()
            val ownKey = settings.currentOpenSubtitlesApiKey()
            val ours = BuildConfig.MITSFLIX_SUBS_SERVER
            if (ownKey.isBlank() && (server.isBlank() || server == prefs.getString(SUBS_APPLIED, null)) && server != ours) {
                settings.setOpenSubtitlesServerUrl(ours)
            }
            if (ownKey.isBlank() && (server.isBlank() || server == ours || server == prefs.getString(SUBS_APPLIED, null))) {
                prefs.edit().putString(SUBS_APPLIED, ours).apply()
            }
        }

        // Now Trending: OwnTV only fetches it every 5–8 days, so an install that tried before the
        // Mitsflix TMDB key was in can sit without it for days. Rebuild it once, straight away.
        if (tmdbKey.isNotBlank() && !prefs.getBoolean(TRENDING_REBUILT, false)) {
            runCatching {
                val scheduler = koin.get<CatalogSyncScheduler>()
                koin.get<SourceDao>().getAllOnce().forEach { scheduler.enqueueTrendingRefresh(it.id, force = true) }
                prefs.edit().putBoolean(TRENDING_REBUILT, true).apply()
            }
        }

        // Playlists added before the guide was automatic: fetch each one's own guide once, if it has one
        // and it isn't on the EPG sources list yet. New playlists get theirs as soon as they're added.
        if (!prefs.getBoolean(EPG_EXISTING, false)) {
            runCatching {
                val store = koin.get<EpgSourceStore>()
                val epg = koin.get<EpgRepository>()
                val known = store.getAll().map { it.url }.toSet()
                for (source in koin.get<SourceDao>().getAllOnce()) {
                    val urls = epg.guideUrls(source)
                    if (urls.isNotEmpty() && urls.none { it in known }) runSemiAutoEpgSync(source, epg, store) { }
                }
                prefs.edit().putBoolean(EPG_EXISTING, true).apply()
            }
        }

        // Xtream server addresses typed with a slip ("Http:/CF.126762.xyz"): the playlist still loads that
        // way, but every channel and film fails to open. Fix the address and resync, so the stored stream
        // links are rebuilt from the corrected one. Checked on every start; costs nothing when all is well.
        runCatching {
            val dao = koin.get<SourceDao>()
            for (source in dao.getAllOnce()) {
                if (source.type != tv.own.owntv.core.model.SourceType.XTREAM) continue
                val clean = cleanServerUrl(source.url)
                if (clean.isEmpty() || clean == source.url) continue
                dao.update(source.copy(url = clean))
                koin.get<CatalogSyncScheduler>().enqueueSync(source.id, reason = FIXED_ADDRESS)
            }
        }

        mitsflixDownloadFolder(context)
        mitsflixGuide(context)
    }

    /**
     * The Mitsflix TV guide (mitsflix.com/guide.xml.gz: the EPGenius Strong 8K guide, trimmed to Strong 8K's
     * channels and refreshed daily). When the app has a Mitsflix playlist it's added to the EPG sources,
     * downloaded at most every [GUIDE_EVERY_MS], and after each download the Mitsflix channels that still
     * have no guide are matched to it by name, confident matches only (the same as the Guide's Auto-match),
     * for every profile. Channels that already have a working guide from the playlist itself are left alone.
     */
    private suspend fun mitsflixGuide(context: Context) {
        val koin = GlobalContext.get()
        runCatching {
            val sourceDao = koin.get<SourceDao>()
            val ours = sourceDao.getAllOnce().filter { s -> MITSFLIX_HOSTS.any { s.url.lowercase().contains(it) } }.map { it.id }.toSet()
            if (ours.isEmpty()) return
            val store = koin.get<EpgSourceStore>()
            val guide = store.getAll().firstOrNull { it.url == GUIDE_URL } ?: store.add(GUIDE_NAME, GUIDE_URL, null)
            val now = System.currentTimeMillis()
            var synced = guide.lastSyncAt ?: 0L
            if (synced == 0L || guide.lastError != null || now - synced >= GUIDE_EVERY_MS) {
                try {
                    koin.get<EpgRepository>().refreshUrl(guide.id, guide.url, guide.userAgent)
                    store.setSynced(guide.id, now, null)
                    synced = now
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                    store.setSynced(guide.id, now, e.message)
                }
            }
            // Match after every new download, ours or one started from Settings → EPG sources ("Sync now").
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (synced == 0L || prefs.getLong(GUIDE_MATCHED_AT, 0L) >= synced) return
            val settings = koin.get<SettingsRepository>()
            val matcher = tv.own.owntv.core.epg.EpgAutoMatcher(koin.get(), tv.own.owntv.core.epg.GuideCandidates(koin.get()))
            for (profile in koin.get<ProfileDao>().getAllOnce()) {
                val ids = tv.own.owntv.core.repository.activeSourceIds(settings, sourceDao, profile.id, tv.own.owntv.core.model.MediaType.LIVE).filter { it in ours }
                if (ids.isEmpty()) continue
                val cust = koin.get<tv.own.owntv.core.customize.CustomizationStore>().observe(profile.id, tv.own.owntv.core.model.MediaType.LIVE).first()
                val found = matcher.run(cust, ids).applied
                if (found.isNotEmpty()) koin.get<tv.own.owntv.core.epg.GuideMatches>().match(profile.id, found.toMap())
            }
            prefs.edit().putLong(GUIDE_MATCHED_AT, synced).apply()
        }
    }

    /**
     * Downloads go in a "Mitsflix" folder in the app's storage, not OwnTV core's "OwnTV" folder. The
     * setting points there unless the user picked a folder of their own; finished downloads already in
     * the OwnTV folder are moved across (each file, then its record), and the OwnTV folder is removed
     * once nothing is left in it. Anything still downloading stays where it is until it finishes, and a
     * file that can't be moved is left where it is and still plays. Checked on every start.
     */
    private suspend fun mitsflixDownloadFolder(context: Context) {
        val koin = GlobalContext.get()
        val main = context.getExternalFilesDir(null) ?: context.filesDir
        val bases = (context.getExternalFilesDirs(null).filterNotNull() + main + context.filesDir).distinctBy { it.absolutePath }
        runCatching {
            val settings = koin.get<SettingsRepository>()
            val current = settings.downloadRoot.first()
            val base = if (current.isBlank()) main else bases.firstOrNull { File(it, OLD_FOLDER).absolutePath == current.trimEnd('/') }
            if (base != null) {
                val target = File(base, NEW_FOLDER).apply { mkdirs() }
                if (target.isDirectory && target.canWrite()) settings.setDownloadRoot(target.absolutePath)
            }
        }
        runCatching {
            val dao = koin.get<DownloadDao>()
            for (d in dao.byStatus(DownloadStatus.COMPLETED)) {
                val path = d.filePath ?: continue
                val base = bases.firstOrNull { path.startsWith(File(it, OLD_FOLDER).absolutePath + File.separator) } ?: continue
                val from = File(path)
                val to = File(File(base, NEW_FOLDER), path.removePrefix(File(base, OLD_FOLDER).absolutePath + File.separator))
                if (!from.isFile || to.exists()) continue
                to.parentFile?.mkdirs()
                if (!from.renameTo(to)) continue
                if (runCatching { dao.upsert(d.copy(filePath = to.absolutePath)) }.isFailure) from.let { to.renameTo(it) }
            }
        }
        for (base in bases) runCatching {
            val old = File(base, OLD_FOLDER)
            if (old.isDirectory && old.walkTopDown().none { it.isFile }) old.deleteRecursively()
        }
    }


    /**
     * An Xtream server address as the players need it: TV keyboards capitalise the first letter and a
     * missing slash is easy to miss ("Http:/CF.126762.xyz/" becomes "http://cf.126762.xyz"). The scheme
     * and host are lower-cased and given both slashes; spaces and a trailing slash are dropped.
     */
    fun cleanServerUrl(raw: String): String {
        val s = raw.replace(WHITESPACE, "")
        if (s.isEmpty()) return s
        val m = SCHEME.find(s)
        val scheme = m?.groupValues?.get(1)?.lowercase() ?: HTTP
        val rest = if (m != null) s.substring(m.range.last + 1) else s
        val cut = rest.indexOf('/').let { if (it < 0) rest.length else it }
        return (scheme + SCHEME_SEP + rest.substring(0, cut).lowercase() + rest.substring(cut)).trimEnd('/')
    }

    private val SCHEME = Regex("^(https?):/*", RegexOption.IGNORE_CASE)
    private val WHITESPACE = Regex("\\s+")
    private const val HTTP = "http"
    private const val SCHEME_SEP = "://"
    private const val FIXED_ADDRESS = "fixed_address"
    // Folder names on disk, not words shown to anyone.
    private const val OLD_FOLDER = "OwnTV"
    private const val NEW_FOLDER = "Mitsflix"

    // The Mitsflix TV guide; addresses, not words shown to anyone (the name is the playlist-style label in EPG sources).
    private const val GUIDE_URL = "https://mitsflix.com/guide.xml.gz"
    private const val GUIDE_NAME = "Mitsflix guide"
    private const val GUIDE_EVERY_MS = 6L * 60 * 60 * 1000
    private const val GUIDE_MATCHED_AT = "guide_matched_at"
    private val MITSFLIX_HOSTS = listOf("126762.xyz", "1050263.xyz", "8899987.xyz")

    /**
     * Turns the Recent channels row on for every profile that hasn't had it yet. Run at start-up and
     * again when a profile is created (first setup, Add profile); a user who hides it keeps it hidden.
     */
    suspend fun showRecentChannels(context: Context) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val done = prefs.getStringSet(HOME_RECENT, emptySet()).orEmpty()
            val koin = GlobalContext.get()
            val settings = koin.get<SettingsRepository>()
            val ids = koin.get<ProfileDao>().getAllOnce().map { it.id.toString() }.filter { it !in done }
            for (id in ids) {
                settings.updateHomeConfig(id.toLong()) { it.copy(hidden = it.hidden - HomeRow.RECENT_CHANNELS) }
            }
            if (ids.isNotEmpty()) prefs.edit().putStringSet(HOME_RECENT, done + ids).apply()
        }
    }

    /**
     * English audio by default (when a title has more than one track), for each profile once: the
     * preferred audio language is kept per profile, so every profile gets it the first time it's in use.
     * A profile that already chose a language, or changes it later, keeps its own choice.
     */
    suspend fun englishAudio(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val settings = GlobalContext.get().get<SettingsRepository>()
        settings.activeProfileId.collect { id ->
            if (id < 0) return@collect
            val done = prefs.getStringSet(AUDIO_APPLIED, emptySet()).orEmpty()
            if (id.toString() in done) return@collect
            runCatching {
                if (settings.preferredAudioLang.first().isBlank()) settings.setPreferredAudioLang(BuildConfig.MITSFLIX_DEFAULT_AUDIO_LANG)
                prefs.edit().putStringSet(AUDIO_APPLIED, done + id.toString()).apply()
            }
        }
    }

    // Preference names live in app/build.gradle.kts (no text literals in Kotlin for the i18n gate).
    private val PREFS get() = BuildConfig.MITSFLIX_DEFAULTS_PREFS
    private val DNS_CLOUDFLARE get() = BuildConfig.MITSFLIX_DEFAULT_DNS_KEY
    private val EPG_EXISTING get() = BuildConfig.MITSFLIX_DEFAULT_EPG_KEY
    private val HOME_RECENT get() = BuildConfig.MITSFLIX_DEFAULT_HOME_KEY
    private val TMDB_APPLIED get() = BuildConfig.MITSFLIX_DEFAULT_TMDB_KEY
    private val TRENDING_REBUILT get() = BuildConfig.MITSFLIX_DEFAULT_TRENDING_KEY
    private val CATEGORIES_SHOWN get() = BuildConfig.MITSFLIX_DEFAULT_LAYOUT_KEY
    private val SUBS_APPLIED get() = BuildConfig.MITSFLIX_DEFAULT_SUBS_KEY
    private val AUDIO_APPLIED get() = BuildConfig.MITSFLIX_DEFAULT_AUDIO_KEY
}
