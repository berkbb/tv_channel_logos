package com.berkbb.channellogos.logos

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.JsonReader
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipFile

enum class LogoSource {
    /** An image on a USB stick or in the TV's storage, put there by the user: preferred over every catalogue. */
    FILE,
    /** Built into the TV's firmware. */
    TV,
    /** github.com/tv-logo/tv-logos */
    GITHUB,
    /** github.com/picons/picons: logos linked to DVB services and service names */
    PICONS,
    /** iptv-org's channel database (logo links to many hosts) */
    IPTV,
    /** Drawn by this app from the channel name, when no logo exists anywhere */
    TEXT
}

/** A logo that could be assigned to a channel. */
class LogoCandidate(
    val source: LogoSource,
    /** The name the source knows the logo by. */
    val name: String,
    val strength: NameMatcher.Strength,
    /** Stable id for caching ("tv:5209", "github:turkey/atv-tr.png"). */
    val id: String,
    /** Where the logo is filed; see [LogoEntry.tier]. */
    val tier: Int = LogoEntry.COUNTRY
)

/**
 * A logo filed under a name key. [tier] says how close its catalogue is to the TV's country:
 * the same name means different channels in different countries (the international "ShowHD"
 * is Discovery Showcase, Turkey's "Show TV" is another channel), so nearer catalogues win.
 */
data class LogoEntry<T>(val value: T, val tier: Int) {
    companion object {
        const val COUNTRY = 0
        const val INTERNATIONAL = 1
        const val OTHER = 2
    }
}

/** Country the TV's channels belong to, in the forms both sources use. */
class Country(val isoCode: String) {
    /** English name, as used by the TV's logo table ("Turkey") and by tv-logos ("turkey"). */
    val englishName: String = java.util.Locale.Builder().setRegion(isoCode).build().getDisplayCountry(Locale.ENGLISH)
        .let { if (it == "Türkiye") "Turkey" else it }
    val gitHubFolder: String = englishName.lowercase(Locale.ROOT).replace(' ', '-')
    val gitHubSuffix: String = isoCode.lowercase(Locale.ROOT)

    override fun equals(other: Any?) = other is Country && other.isoCode == isoCode
    override fun hashCode() = isoCode.hashCode()

    companion object {
        fun ofDevice(): Country = Country(Locale.getDefault().country.ifEmpty { "TR" })

        /**
         * Countries whose catalogues are added when the TV turns out to carry their channels
         * (see ForeignChannels): Romanian channels on a Turkish TV, for example.
         */
        val EXTRA = listOf(Country("RO"))
    }
}

/**
 * The logos built into Philips (TP Vision) TV firmware: PNGs and a name → logo table inside the
 * system app that fills in channel logos. Read-only; the app reads it straight from the APK.
 */
class BuiltInLogoSource(private val context: Context) {

    private var apk: File? = null
    private val byKey = HashMap<String, LogoEntry<Int>>()

    val available: Boolean get() = apk != null
    val size: Int get() = byKey.size

    /**
     * Loads the table: [country] first, then "international", then every other country as a
     * fallback (foreign channels on the same satellite, e.g. Russian ones on Türksat).
     */
    fun load(country: Country) {
        val file = findApk() ?: return
        apk = file
        // Building the keys takes seconds on a TV; the result is kept until the firmware changes.
        val index = File(context.filesDir, "tv-logo-index-${country.isoCode}-${file.length()}-${file.lastModified()}.tsv")
        if (index.exists() && readIndex(index)) return
        byKey.clear()
        build(file, country)
        context.filesDir.listFiles { f -> f.name.startsWith("tv-logo-index-") }?.forEach { it.delete() }
        index.bufferedWriter().use { out ->
            for ((key, entry) in byKey) out.append(key).append('\t').append(entry.value.toString()).append('\t').append(entry.tier.toString()).append('\n')
        }
    }

    private fun readIndex(index: File): Boolean = runCatching {
        index.forEachLine { line ->
            val fields = line.split('\t')
            byKey[fields[0]] = LogoEntry(fields[1].toInt(), fields[2].toInt())
        }
        byKey.isNotEmpty()
    }.getOrDefault(false)

    private fun build(file: File, country: Country) {
        val db = File(context.cacheDir, "ChannelLogoDatabase.db")
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(DB_ENTRY) ?: return
            zip.getInputStream(entry).use { input -> db.outputStream().use { input.copyTo(it) } }
        }
        // One pass over the table; rows are then filed country first, international next, the rest last.
        val rows = ArrayList<Triple<Int, String, Int>>()
        SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use { sqlite ->
            sqlite.rawQuery("SELECT Country, SecondaryLogoName, LogoId FROM ChannelLogoTable", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    val tier = when (cursor.getString(0)) {
                        country.englishName -> LogoEntry.COUNTRY
                        "international" -> LogoEntry.INTERNATIONAL
                        else -> LogoEntry.OTHER
                    }
                    rows += Triple(tier, name, cursor.getInt(2))
                }
            }
        }
        db.delete()
        rows.sortBy { it.first } // stable: table order kept within a tier
        for ((tier, name, logoId) in rows) {
            for (key in NameMatcher.logoKeys(name)) byKey.putIfAbsent(key, LogoEntry(logoId, tier))
        }
    }

    fun entries(): Map<String, LogoEntry<Int>> = byKey

    fun read(logoId: Int): ByteArray {
        val file = apk ?: error("Built-in logos not available")
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("assets/Logos/sys/$logoId.png") ?: error("Logo $logoId not found")
            return zip.getInputStream(entry).use { it.readBytes() }
        }
    }

    private fun findApk(): File? {
        val known = runCatching {
            File(context.packageManager.getApplicationInfo(TP_VISION_PROVIDER, 0).sourceDir)
        }.getOrNull()
        if (known != null && hasTable(known)) return known
        // Other firmware versions may name the package differently; look for the table itself.
        return File("/system/app").listFiles()?.asSequence()
            ?.flatMap { dir -> dir.listFiles()?.asSequence().orEmpty() }
            ?.filter { it.name.endsWith(".apk") && it.name.contains("content", ignoreCase = true) }
            ?.firstOrNull { hasTable(it) }
    }

    private fun hasTable(apk: File): Boolean =
        apk.canRead() && runCatching { ZipFile(apk).use { it.getEntry(DB_ENTRY) != null } }.getOrDefault(false)

    private companion object {
        const val TP_VISION_PROVIDER = "com.example.tvcontentprovider"
        const val DB_ENTRY = "assets/Logos/ChannelLogoDatabase.db"
    }
}

/**
 * Community logos from github.com/tv-logo/tv-logos (countries/<country>/<name>-<cc>.png).
 * The repository has no license, so nothing is bundled: logos are downloaded on the TV for the
 * owner's personal use.
 */
class GitHubLogoSource(private val context: Context) {

    /** Key → "folder/file.png". */
    private val byKey = HashMap<String, LogoEntry<String>>()

    val size: Int get() = byKey.size

    /**
     * Loads the file lists of [country]'s folder, then the international, UK and US folders
     * (pay-TV channels carried in many countries). Cached lists are used when GitHub cannot be
     * reached; fails only if no list at all could be loaded.
     */
    fun load(country: Country, refresh: Boolean = false, extra: List<Country> = emptyList()) {
        byKey.clear()
        if (refresh) File(context.cacheDir, "github").deleteRecursively()
        val folders = linkedMapOf(country.gitHubFolder to country.gitHubSuffix)
        // Countries whose channels the TV also carries come before the international folders.
        for (other in extra) folders.putIfAbsent(other.gitHubFolder, other.gitHubSuffix)
        for ((folder, suffix) in EXTRA_FOLDERS) folders.putIfAbsent(folder, suffix)
        var loaded = 0
        for ((folder, suffix) in folders) {
            val tier = if (folder == country.gitHubFolder) LogoEntry.COUNTRY else LogoEntry.INTERNATIONAL
            val json = runCatching { listing(folder, refresh) }.getOrNull() ?: continue
            loaded++
            val files = JSONArray(json)
            for (i in 0 until files.length()) {
                val name = files.getJSONObject(i).optString("name")
                val key = NameMatcher.gitHubKey(name, suffix) ?: continue
                for (variant in listOfNotNull(key, NameMatcher.withoutQuality(key))) {
                    byKey.putIfAbsent(variant, LogoEntry("$folder/$name", tier))
                }
            }
        }
        check(loaded > 0) { "No GitHub logo list could be loaded" }
    }

    fun entries(): Map<String, LogoEntry<String>> = byKey

    /** Name keys of [country]'s folder (the cached list is used when GitHub cannot be reached). */
    fun folderKeys(country: Country): Set<String> {
        val files = JSONArray(listing(country.gitHubFolder, refresh = false))
        return (0 until files.length()).mapNotNullTo(HashSet()) { i ->
            NameMatcher.gitHubKey(files.getJSONObject(i).optString("name"), country.gitHubSuffix)
        }
    }

    /** [path] is "folder/file.png" as stored in [entries]. */
    fun read(path: String): ByteArray {
        val cached = File(File(context.cacheDir, "github"), path)
        if (cached.exists()) return cached.readBytes()
        val bytes = httpGet("https://raw.githubusercontent.com/$REPO/main/countries/$path")
        cached.parentFile?.mkdirs()
        cached.writeBytes(bytes)
        return bytes
    }

    /** When the lists were last downloaded (0 if never). */
    fun updatedAt(country: Country): Long = File(context.filesDir, "github-${country.gitHubFolder}.json").lastModified()

    private fun listing(folder: String, refresh: Boolean): String {
        val cache = File(context.filesDir, "github-$folder.json")
        // The catalogue changes rarely; a day-old list saves four requests on every start.
        if (!refresh && cache.exists() && System.currentTimeMillis() - cache.lastModified() < LISTING_MAX_AGE_MS) return cache.readText()
        return runCatching {
            httpGet("https://api.github.com/repos/$REPO/contents/countries/$folder", MAX_INDEX_BYTES)
                .toString(Charsets.UTF_8).also { cache.writeText(it) }
        }.getOrElse { if (cache.exists()) cache.readText() else throw it }
    }

    private companion object {
        const val REPO = "tv-logo/tv-logos"
        val EXTRA_FOLDERS = listOf("international" to "int", "united-kingdom" to "uk", "united-states" to "us")
        const val LISTING_MAX_AGE_MS = 24 * 60 * 60 * 1000L
    }
}

/**
 * Logos from github.com/picons/picons (GPL-3.0, so downloaded on the TV, never bundled). Its
 * `srp.index` links DVB services ("SID_TSID_ONID_NAMESPACE" → logo name) and `snp.index` service
 * names to logos; the logos themselves are SVG or PNG files in `build-source/logos`.
 */
class PiconsSource(private val context: Context) {

    /** Name key → logo name. */
    private val byKey = HashMap<String, LogoEntry<String>>()
    /** "SID_TSID_ONID" → logo name. */
    private val byService = HashMap<String, String>()

    val size: Int get() = byService.size + byKey.size

    fun load(country: Country, refresh: Boolean = false, extra: List<Country> = emptyList()) {
        byKey.clear()
        byService.clear()
        if (refresh) File(context.cacheDir, "picons").deleteRecursively()
        val services = parseIndex(index("srp.index", refresh))
        val preferred = (listOf(country) + extra).flatMap { PREFERRED_NAMESPACES[it.isoCode].orEmpty() }
        byService += servicesFor(services, preferred)
        // Service names come from every satellite and country, so they are only a fallback.
        for ((name, logo) in parseIndex(index("snp.index", refresh))) {
            for (key in NameMatcher.logoKeys(name)) byKey.putIfAbsent(key, LogoEntry(logo, LogoEntry.INTERNATIONAL))
        }
    }

    fun entries(): Map<String, LogoEntry<String>> = byKey

    fun services(): Map<String, String> = byService

    /** When the indexes were last downloaded (0 if never). */
    fun updatedAt(): Long = File(context.filesDir, "picons-srp.index").lastModified()

    /** The logo [name] as PNG: the requested [style] variant (light, dark, or default), falling back to default. */
    fun read(name: String, style: String = "default"): ByteArray {
        val variant = if (style in listOf("light", "dark")) style else "default"
        val cached = File(File(context.cacheDir, "picons"), "$name.$variant.png")
        if (cached.exists()) return cached.readBytes()
        val png = if (variant != "default") {
            runCatching { httpGet("$RAW/build-source/logos/$name.$variant.png") }.getOrNull()
                ?: runCatching { LogoImage.fromSvg(httpGet("$RAW/build-source/logos/$name.$variant.svg")) }.getOrNull()
                ?: runCatching { httpGet("$RAW/build-source/logos/$name.default.png") }.getOrNull()
                ?: LogoImage.fromSvg(httpGet("$RAW/build-source/logos/$name.default.svg"))
        } else {
            runCatching { httpGet("$RAW/build-source/logos/$name.default.png") }.getOrNull()
                ?: LogoImage.fromSvg(httpGet("$RAW/build-source/logos/$name.default.svg"))
        }
        cached.parentFile?.mkdirs()
        cached.writeBytes(png)
        return png
    }

    private fun index(name: String, refresh: Boolean): List<String> {
        val cache = File(context.filesDir, "picons-$name")
        if (!refresh && cache.exists() && System.currentTimeMillis() - cache.lastModified() < INDEX_MAX_AGE_MS) return cache.readLines()
        return runCatching {
            httpGet("$RAW/build-source/$name", MAX_INDEX_BYTES).also { cache.writeBytes(it) }.toString(Charsets.UTF_8).lines()
        }.getOrElse { if (cache.exists()) cache.readLines() else throw it }
    }

    companion object {
        private const val RAW = "https://raw.githubusercontent.com/picons/picons/master"
        private const val INDEX_MAX_AGE_MS = 24 * 60 * 60 * 1000L

        /**
         * Satellite namespaces (orbital position) whose services win when the same IDs are used
         * on several satellites: the TV provider does not say which satellite a channel is on.
         */
        private val PREFERRED_NAMESPACES = mapOf(
            "TR" to listOf("1A40000"), // Türksat 42°E
            // Romanian packages: Thor 0.8°W, Hellas Sat 39°E, Eutelsat 16°E, Astra 23.5°E
            "RO" to listOf("E080000", "1860000", "A00000", "EB0000")
        )

        /** "key=value" lines; comments and malformed lines are skipped. */
        internal fun parseIndex(lines: List<String>): List<Pair<String, String>> = lines.mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0 || line.startsWith("#")) null
            else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
        }

        /**
         * "SID_TSID_ONID" → logo name from service references "SID_TSID_ONID_NAMESPACE". When
         * satellites disagree about a service, the logo of the [preferredNamespaces] is used; if
         * none or several disagreeing ones are preferred, the service is left out rather than guessed.
         */
        internal fun servicesFor(references: List<Pair<String, String>>, preferredNamespaces: Collection<String>): Map<String, String> {
            val byIds = LinkedHashMap<String, MutableList<Pair<String, String>>>()
            for ((reference, logo) in references) {
                val parts = reference.uppercase(java.util.Locale.ROOT).split('_')
                if (parts.size != 4) continue
                byIds.getOrPut("${parts[0]}_${parts[1]}_${parts[2]}") { ArrayList() } += parts[3] to logo
            }
            val result = HashMap<String, String>()
            for ((ids, logos) in byIds) {
                val preferred = logos.filter { it.first in preferredNamespaces }.map { it.second }.distinct()
                val all = logos.map { it.second }.distinct()
                when {
                    preferred.size == 1 -> result[ids] = preferred[0]
                    preferred.isEmpty() && all.size == 1 -> result[ids] = all[0]
                }
            }
            return result
        }
    }
}

/**
 * Logos the user put on a USB stick or in the TV's own storage: PNG/JPEG/WebP files, matched by
 * file name ("ATV HD.png", "show-tv.jpg") and offered for browsing. Needs the storage read permission.
 */
class FileLogoSource {

    /** A place to look in: a USB stick, or the TV's shared storage ([internal]). */
    data class Place(val dir: File, val internal: Boolean)

    private val byKey = HashMap<String, LogoEntry<String>>()
    private val all = ArrayList<File>()

    val size: Int get() = all.size

    /** All images found, for picking by hand. */
    fun files(): List<File> = all

    fun load() {
        byKey.clear()
        all.clear()
        for (place in places()) collect(place.dir, depth = 0)
        // Stable sort: for the same name a stick's file stays ahead of the TV's and wins the key.
        all.sortBy { it.name.lowercase(java.util.Locale.ROOT) }
        for (file in all) {
            for (key in NameMatcher.logoKeys(file.nameWithoutExtension)) byKey.putIfAbsent(key, LogoEntry(file.path, LogoEntry.COUNTRY))
        }
    }

    fun entries(): Map<String, LogoEntry<String>> = byKey

    fun read(path: String): ByteArray {
        val file = File(path)
        check(file.length() <= MAX_FILE_BYTES) { "File larger than $MAX_FILE_BYTES bytes: $path" }
        return file.readBytes()
    }

    /**
     * USB sticks, then the TV's storage. Removable volumes are mounted under /storage next to the
     * built-in "emulated" one; links there ("sdcard") lead back to the TV's storage and are skipped.
     */
    fun places(): List<Place> {
        val sticks = File("/storage").listFiles()
            ?.filter { it.isDirectory && it.name != "emulated" && it.name != "self" && it.canRead() }
            ?.filter { runCatching { it.canonicalPath == it.absolutePath }.getOrDefault(false) }
            ?.sortedBy { it.name }
            .orEmpty()
            .map { Place(it, internal = false) }
        @Suppress("DEPRECATION")
        val internal = android.os.Environment.getExternalStorageDirectory()
            ?.takeIf { it.canRead() }
            ?.let { Place(it, internal = true) }
        return sticks + listOfNotNull(internal)
    }

    /** One folder for browsing: its folders, then its images, each by name. */
    fun browse(dir: File): List<File> {
        val entries = dir.listFiles().orEmpty()
        val folders = entries.filter { it.isDirectory && isBrowsedFolder(it.name) }.sortedBy { it.name.lowercase(java.util.Locale.ROOT) }
        val images = entries.filter { it.isFile && isLogoFile(it.name) }.sortedBy { it.name.lowercase(java.util.Locale.ROOT) }
        return folders + images
    }

    private fun collect(dir: File, depth: Int) {
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            if (all.size >= MAX_FILES) return
            if (entry.isDirectory) {
                if (depth < MAX_DEPTH && isBrowsedFolder(entry.name)) collect(entry, depth + 1)
            } else if (isLogoFile(entry.name)) {
                all += entry
            }
        }
    }

    companion object {
        /**
         * An image worth offering. Hidden files are skipped: macOS leaves "._ATV.png" metadata next
         * to every file it copies, which is no image but has the same key as the real logo.
         */
        fun isLogoFile(name: String): Boolean =
            !name.startsWith(".") && name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in EXTENSIONS

        /**
         * A folder that may hold the user's logos. Hidden folders, apps' data ("Android", where this
         * app also stages the PNGs it writes) and the logo backups (PNGs named by channel id) are not.
         */
        fun isBrowsedFolder(name: String): Boolean =
            !name.startsWith(".") && name !in SKIPPED_FOLDERS

        /** Whether [path] is in the TV's own storage rather than on a USB stick. */
        fun isInternal(path: String): Boolean =
            path.startsWith("/storage/emulated/") || path.startsWith("/sdcard/")

        private val EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
        private val SKIPPED_FOLDERS = setOf("Android", "LOST.DIR", com.berkbb.channellogos.backup.LogoBackups.USB_FOLDER)
        const val MAX_DEPTH = 3
        /** Largest image read from a stick or the TV's storage (a 12 MP photo is well below). */
        const val MAX_FILE_BYTES = 32L * 1024 * 1024
        const val MAX_FILES = 3000
    }
}

/**
 * Logos from the iptv-org database (github.com/iptv-org/database, public domain data): channel
 * names and alternative names with links to logos hosted elsewhere. The two JSON files are ~14 MB
 * and take ~20 s to read on a TV, so the app ships a snapshot (assets, made by
 * tools/iptv_org_snapshot.py) and downloads a fresh list in the background once a week.
 *
 * Both are kept as "name \t logo URL \t country" rows; tiers follow the TV's country (and any
 * [Country.EXTRA] whose channels the TV carries) when loading, so no rebuild is needed for them.
 */
class IptvOrgSource(private val context: Context) {

    private class Row(val name: String, val url: String, val country: String)

    private val byKey = HashMap<String, LogoEntry<String>>()
    private var rows: List<Row>? = null
    private val downloadLock = Any()
    private val list get() = File(context.filesDir, LIST)

    val size: Int get() = byKey.size

    /** The downloaded list is missing or older than a week: [refreshList] should run. */
    val stale: Boolean get() = !list.exists() || System.currentTimeMillis() - list.lastModified() > LIST_MAX_AGE_MS

    /** [refresh] downloads the list first (and fails if that fails); otherwise nothing is downloaded. */
    fun load(country: Country, refresh: Boolean = false, extra: List<Country> = emptyList()) {
        if (refresh) {
            File(context.cacheDir, "iptv").deleteRecursively()
            download()
        }
        val all = rows ?: readRows().also { rows = it }
        val tiered = all.map { row ->
            val tier = when (row.country) {
                country.isoCode -> LogoEntry.COUNTRY
                in extra.map { it.isoCode } -> LogoEntry.INTERNATIONAL
                else -> LogoEntry.OTHER
            }
            tier to row
        }.sortedBy { it.first } // stable: list order kept within a tier
        byKey.clear()
        for ((tier, row) in tiered) {
            for (key in NameMatcher.logoKeys(row.name)) byKey.putIfAbsent(key, LogoEntry(row.url, tier))
        }
    }

    /** Downloads a fresh list when [stale]; used in the background. Returns whether it did. */
    fun refreshList(): Boolean {
        synchronized(downloadLock) {
            // Checked under the lock: a download that just finished is not repeated.
            if (!stale) return false
            download()
            return true
        }
    }

    fun entries(): Map<String, LogoEntry<String>> = byKey

    /** When the list was last downloaded (0 if the bundled snapshot is in use). */
    fun updatedAt(): Long = list.lastModified()

    fun read(url: String): ByteArray {
        val cached = File(File(context.cacheDir, "iptv"), url.hashCode().toUInt().toString(16))
        if (cached.exists()) return cached.readBytes()
        val bytes = httpGet(url)
        cached.parentFile?.mkdirs()
        cached.writeBytes(bytes)
        return bytes
    }

    private fun readRows(): List<Row> {
        val lines = if (list.exists()) list.readLines()
        else context.assets.open(SNAPSHOT).use { java.util.zip.GZIPInputStream(it).bufferedReader().readLines() }
        return lines.mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size == 3) Row(fields[0], fields[1], fields[2]) else null
        }
    }

    /** One at a time: the background refresh and "Update Logos from the Internet" write the same `.part` file. */
    private fun download() = synchronized(downloadLock) { downloadList() }

    private fun downloadList() {
        // Channel id → logo URL: the channel's own logo (not a feed's), raster formats only.
        val logos = HashMap<String, String>()
        stream("$API/logos.json") { reader ->
            reader.beginArray()
            while (reader.hasNext()) {
                var channel: String? = null
                var url: String? = null
                var feed: String? = null
                var format: String? = null
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "channel" -> channel = reader.nextStringOrNull()
                        "url" -> url = reader.nextStringOrNull()
                        "feed" -> feed = reader.nextStringOrNull()
                        "format" -> format = reader.nextStringOrNull()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (channel != null && url != null && feed == null && format?.uppercase(java.util.Locale.ROOT) != "SVG") logos.putIfAbsent(channel, url)
            }
            reader.endArray()
        }
        val partial = File(list.path + ".part")
        partial.bufferedWriter().use { out ->
            stream("$API/channels.json") { reader ->
                reader.beginArray()
                while (reader.hasNext()) {
                    var id: String? = null
                    var countryCode: String? = null
                    val names = ArrayList<String>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "id" -> id = reader.nextStringOrNull()
                            "country" -> countryCode = reader.nextStringOrNull()
                            "name" -> reader.nextStringOrNull()?.let { names += it }
                            "alt_names" -> {
                                reader.beginArray()
                                while (reader.hasNext()) reader.nextStringOrNull()?.let { names += it }
                                reader.endArray()
                            }
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    val url = logos[id] ?: continue
                    for (name in names.distinct()) {
                        out.append(name.replace('\t', ' ').replace('\n', ' ')).append('\t').append(url).append('\t')
                            .append(countryCode.orEmpty()).append('\n')
                    }
                }
                reader.endArray()
            }
        }
        check(partial.length() > 0) { "iptv-org list is empty" }
        partial.renameTo(list)
        rows = null
        // Lists of the earlier per-country format are no longer read.
        context.filesDir.listFiles { f -> f.name.startsWith("iptv-org-") && f.name != LIST }?.forEach { it.delete() }
    }

    private fun stream(url: String, read: (JsonReader) -> Unit) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", USER_AGENT)
        try {
            check(connection.responseCode == 200) { "HTTP ${connection.responseCode} for $url" }
            JsonReader(connection.inputStream.bufferedReader()).use(read)
        } finally {
            connection.disconnect()
        }
    }

    private fun JsonReader.nextStringOrNull(): String? =
        if (peek() == android.util.JsonToken.NULL) { nextNull(); null } else nextString()

    private companion object {
        const val API = "https://iptv-org.github.io/api"
        const val LIST = "iptv-org-channels.tsv"
        const val SNAPSHOT = "iptv-org-channels.tsv.gz"
        const val LIST_MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000L
    }
}

internal const val USER_AGENT = "tv-channel-logos"

/** Largest logo image taken from the internet; real logos are far smaller. */
internal const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
/** Largest catalogue index or file list (picons' srp.index is the biggest, a few megabytes). */
internal const val MAX_INDEX_BYTES = 32 * 1024 * 1024

/** Reads [input] to its end; fails instead of filling the memory when it holds more than [limit] bytes. */
internal fun readLimited(input: java.io.InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        check(out.size() + read <= limit) { "More than $limit bytes" }
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/** Downloads [url], following redirects (logo hosts often redirect); at most [limit] bytes. */
internal fun httpGet(url: String, limit: Int = MAX_IMAGE_BYTES): ByteArray {
    var target = URL(url)
    repeat(5) {
        val connection = target.openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("User-Agent", USER_AGENT)
        try {
            when (val code = connection.responseCode) {
                200 -> return connection.inputStream.use { readLimited(it, limit) }
                301, 302, 303, 307, 308 -> target = URL(target, connection.getHeaderField("Location"))
                else -> error("HTTP $code for $url")
            }
        } finally {
            connection.disconnect()
        }
    }
    error("Too many redirects for $url")
}

/** Philips channel logos are 136×104; other logos are fitted into that box, keeping their shape. */
object LogoImage {
    const val WIDTH = 136
    const val HEIGHT = 104

    fun fit(png: ByteArray): ByteArray {
        // A photo picked from the TV's storage can be 12 MP: decode it reduced, still well above the box.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
        val sample = sampleSize(bounds.outWidth, bounds.outHeight)
        val source = BitmapFactory.decodeByteArray(png, 0, png.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: error("Not an image")
        if (source.width == WIDTH && source.height == HEIGHT) return png
        val scale = minOf(WIDTH.toFloat() / source.width, HEIGHT.toFloat() / source.height)
        val width = source.width * scale
        val height = source.height * scale
        val out = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val left = (WIDTH - width) / 2
        val top = (HEIGHT - height) / 2
        Canvas(out).drawBitmap(source, null, RectF(left, top, left + width, top + height), Paint(Paint.FILTER_BITMAP_FLAG))
        return png(out)
    }

    /**
     * How much [fit] reduces a [width]×[height] image while decoding. The side that decides the
     * fitted size (the one further over the box) stays at least twice its share of the box; going
     * by the other side would decode a very wide or very tall image (60000×200) at full size.
     */
    internal fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= WIDTH * 2 || height / (sample * 2) >= HEIGHT * 2) sample *= 2
        return sample
    }

    /** Largest logo file written unchanged (a backup's logo); [isLogo] also bounds its sides. */
    const val MAX_LOGO_BYTES = 8 * 1024 * 1024
    private const val MAX_LOGO_SIDE = 4096

    /** Whether [bytes] are an image of a size a channel logo can have; checked before a backup's file is written as it is. */
    fun isLogo(bytes: ByteArray): Boolean {
        if (bytes.size > MAX_LOGO_BYTES) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outWidth in 1..MAX_LOGO_SIDE && bounds.outHeight in 1..MAX_LOGO_SIDE
    }

    /** [LogoQuality] issues of a downloaded logo (its original size, before [fit]). */
    fun quality(bytes: ByteArray): Set<LogoQuality.Issue> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return emptySet()
        // Colours are judged on a reduced copy; the size check uses the real size.
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 128) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return emptySet()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val issues = LogoQuality.assess(bitmap.width, bitmap.height, pixels).toMutableSet()
        issues.remove(LogoQuality.Issue.SMALL)
        if (maxOf(bounds.outWidth, bounds.outHeight) < LogoQuality.MIN_SIDE) issues += LogoQuality.Issue.SMALL
        return issues
    }

    /** An SVG logo drawn into a PNG whose longer side is [SVG_SIZE] px; [fit] shrinks it later. */
    fun fromSvg(svgBytes: ByteArray): ByteArray {
        val svg = com.caverock.androidsvg.SVG.getFromInputStream(svgBytes.inputStream())
        val box = svg.documentViewBox
            ?: RectF(0f, 0f, svg.documentWidth.takeIf { it > 0 } ?: SVG_SIZE.toFloat(), svg.documentHeight.takeIf { it > 0 } ?: SVG_SIZE.toFloat())
        check(box.width() > 0 && box.height() > 0) { "SVG without a size" }
        val scale = SVG_SIZE / maxOf(box.width(), box.height())
        val width = (box.width() * scale).toInt().coerceAtLeast(1)
        val height = (box.height() * scale).toInt().coerceAtLeast(1)
        // With a view box set, the document size scales the drawing instead of cropping it.
        svg.setDocumentViewBox(box.left, box.top, box.width(), box.height())
        svg.setDocumentWidth(width.toFloat())
        svg.setDocumentHeight(height.toFloat())
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        svg.renderToCanvas(Canvas(out))
        return png(out)
    }

    private const val SVG_SIZE = 400

    /**
     * A logo drawn from the channel's name, for channels no catalogue knows: bold dark text on a
     * light tile like the TV's own logos, shrunk until it fits in two lines.
     */
    fun text(name: String): ByteArray {
        val out = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val tile = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2F2F7.toInt() }
        canvas.drawRoundRect(RectF(2f, 2f, WIDTH - 2f, HEIGHT - 2f), 12f, 12f, tile)
        val paint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1C1C1E.toInt()
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
        }
        val text = name.trim()
        val maxWidth = WIDTH - 16
        var size = 34f
        var layout: android.text.StaticLayout
        while (true) {
            paint.textSize = size
            layout = android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidth)
                .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(2)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
            val widest = (0 until layout.lineCount).maxOf { layout.getLineWidth(it) }
            val fits = layout.lineCount <= 2 && layout.height <= HEIGHT - 12 && widest <= maxWidth &&
                (0 until layout.lineCount).none { layout.getEllipsisCount(it) > 0 }
            if (fits || size <= 12f) break
            size -= 2f
        }
        canvas.save()
        canvas.translate(8f, (HEIGHT - layout.height) / 2f)
        layout.draw(canvas)
        canvas.restore()
        return png(out)
    }

    private fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { stream ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        stream.toByteArray()
    }
}
