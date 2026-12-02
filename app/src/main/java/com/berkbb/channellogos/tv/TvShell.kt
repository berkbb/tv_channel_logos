package com.berkbb.channellogos.tv

import android.content.Context
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.io.IOException

/** A channel of the TV's channel list, as the TV provider stores it. */
data class Channel(
    val id: Long,
    val number: String,
    val name: String,
    val inputId: String,
    val hasLogo: Boolean,
    /** A radio station (audio-only service); these rarely have logos anywhere. */
    val isRadio: Boolean = false,
    /**
     * The DVB service as "SID_TSID_ONID" in uppercase hex, the way picons' service references
     * write it ("2BD_8_1"); null when the TV provider has no broadcast IDs for the channel.
     */
    val serviceKey: String? = null
)

/** [Channel.serviceKey] from the provider's decimal IDs; null for channels without DVB IDs. */
internal fun serviceKey(onid: String?, tsid: String?, sid: String?): String? {
    val ids = listOf(sid, tsid, onid).map { it?.toIntOrNull() ?: 0 }
    // Analogue and IP channels have no service or original network ID (0 in the provider).
    if (ids[0] <= 0 || ids[2] <= 0) return null
    return ids.joinToString("_") { Integer.toHexString(it).uppercase(java.util.Locale.ROOT) }
}

/**
 * What reading channels' logos gave: [logos] for channels that have one, [none] for channels the
 * TV says have no logo, [failed] for channels whose logo the TV could not hand over. An id in
 * none of them got no answer at all (the helper stopped, or its reply was cut). Only [none] means
 * "no logo": a failed or missing answer must never be saved as a channel's original state.
 */
class LogoRead(val logos: Map<Long, ByteArray>, val none: Set<Long>, val failed: Set<Long>) {
    companion object {
        /** The reply of `TvLogoTool dump` for [ids]; lines about other ids are ignored. */
        internal fun parse(output: String, ids: Collection<Long>): LogoRead {
            val asked = ids.toSet()
            val logos = HashMap<Long, ByteArray>()
            val none = HashSet<Long>()
            val failed = HashSet<Long>()
            for (line in output.lineSequence()) {
                if (line.startsWith("NONE ")) {
                    line.removePrefix("NONE ").trim().toLongOrNull()?.takeIf { it in asked }?.let { none += it }
                    continue
                }
                if (line.startsWith("FAIL ")) {
                    line.removePrefix("FAIL ").trim().substringBefore(' ').toLongOrNull()?.takeIf { it in asked }?.let { failed += it }
                    continue
                }
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val id = line.substring(0, tab).toLongOrNull()?.takeIf { it in asked } ?: continue
                runCatching { java.util.Base64.getDecoder().decode(line.substring(tab + 1).trim()) }
                    .onSuccess { if (it.isNotEmpty()) logos[id] = it }
            }
            // One answer per id: a logo wins, and an id answered both ways is not trusted as "none".
            none -= logos.keys
            failed -= logos.keys
            none -= failed
            return LogoRead(logos, none, failed)
        }
    }
}

/**
 * Shell access to this TV through its own adbd ("network debugging", localhost:5555). The shell
 * user may read and write every channel's logo, which no ordinary app can; the work itself is
 * done by [com.berkbb.channellogos.tool.TvLogoTool], run from this app's APK.
 *
 * The first connection makes the TV ask whether to allow this app's key; after "Always allow"
 * it connects silently.
 */
class TvShell(private val context: Context) : AutoCloseable {

    private var dadb: Dadb? = null

    /** Connects; blocks while the TV shows its "Allow debugging?" prompt. */
    fun connect() {
        if (dadb != null) return
        val keyDir = File(context.filesDir, "adb")
        val privateKey = File(keyDir, "adbkey")
        val publicKey = File(keyDir, "adbkey.pub")
        if (!privateKey.exists()) AdbKeyPair.generate(privateKey, publicKey)
        val connection = Dadb.create(HOST, PORT, AdbKeyPair.read(privateKey, publicKey))
        // Dadb connects lazily: the first command performs (and waits for) the handshake.
        val probe = connection.shell("echo ok")
        check(probe.output.trim() == "ok") { "Unexpected shell reply: ${probe.allOutput}" }
        dadb = connection
    }

    /**
     * Checks whether the TV's TV Provider is reachable and supports channel logos.
     * Returns failure if the TV or shell user lacks logo support.
     */
    fun probe(): Result<Unit> = runCatching {
        val response = withConnection { it.shell(tool("probe")) }
        check(response.exitCode == 0) { response.allOutput.ifBlank { "TvLogoTool probe failed (${response.exitCode})" } }
        val output = response.output.trim()
        if (output.startsWith("FAIL ")) {
            error(output.removePrefix("FAIL ").trim())
        }
        check(output.startsWith("OK")) { "Unexpected probe output: $output" }
    }

    /** The TV's broadcast (tuner) channels, with whether each has a logo. */
    fun listChannels(): List<Channel> {
        val response = withConnection { it.shell(tool("list")) }
        check(response.exitCode == 0) { response.allOutput.ifBlank { "TvLogoTool list failed (${response.exitCode})" } }
        val tunerInputs = tunerInputIds()
        return response.output.lineSequence()
            .mapNotNull { line ->
                val fields = line.split('\t')
                if (fields.size < 5) return@mapNotNull null
                Channel(
                    id = fields[0].toLongOrNull() ?: return@mapNotNull null,
                    number = fields[1],
                    name = fields[2],
                    inputId = fields[3],
                    hasLogo = (fields[4].toLongOrNull() ?: 0L) > 0L,
                    isRadio = fields.getOrNull(5) == "SERVICE_TYPE_AUDIO",
                    serviceKey = serviceKey(fields.getOrNull(6), fields.getOrNull(7), fields.getOrNull(8))
                )
            }
            .filter { channel ->
                if (tunerInputs.isNotEmpty()) channel.inputId in tunerInputs
                else channel.inputId.contains("/HW") && channel.number.isNotBlank()
            }
            .toList()
    }

    /**
     * Writes logos ([channel id] → PNG file). The files must be readable by the shell user, i.e.
     * in this app's external files directory ([logoDirectory]); adb's file transfer is not used
     * (on Android 8 the TV's adbd dropped the connection during every push).
     * [sha256] is the lowercase hex digest of each logo. Returns the ids that were written.
     */
    fun writeLogos(logos: Map<Long, File>, sha256: Map<Long, String>, onProgress: (done: Int) -> Unit, restartTv: Boolean = true): Set<Long> {
        val written = HashSet<Long>()
        // Batches keep each command line short; a batch is redone whole after a reconnect.
        // The files lie where other apps may write on Android 10 and older, so each goes with the
        // SHA-256 of the logo meant for it and the helper writes only what matches.
        for (batch in logos.entries.chunked(WRITE_BATCH_SIZE)) {
            val args = batch.joinToString(" ", prefix = "writesum ") { (id, file) -> "$id ${file.absolutePath} ${sha256.getValue(id)}" }
            val response = withConnection { it.shell(tool(args)) }
            response.output.lineSequence()
                .filter { it.startsWith("OK ") }
                .mapNotNull { it.removePrefix("OK ").trim().toLongOrNull() }
                .forEach { written += it }
            response.output.lineSequence().filter { it.startsWith("FAIL ") }.forEach { android.util.Log.w("ChannelLogos", it) }
            onProgress(written.size)
        }
        if (written.isNotEmpty() && restartTv) refreshTvUi()
        return written
    }

    /**
     * The TV's own channel screens keep logos in a memory cache keyed by the logo's address and do
     * not drop it when the logo changes (Philips: "ZapbarUtils: getBitmapFromUri() in cache"), so a
     * replaced logo kept showing the old picture. The app is restarted (this app is in front while
     * writing, so nothing being watched is interrupted; the TV app comes back on its own with a
     * fresh cache). `am kill` is not enough: it spares these system apps' service processes.
     */
    private fun refreshTvUi() {
        val command = liveTvPackages().joinToString("; ") { "am force-stop $it" }
        runCatching { withConnection { it.shell(command) } }
            .onFailure { android.util.Log.w("ChannelLogos", "Could not refresh the TV's channel screens", it) }
    }

    /**
     * Apps that show the TV's channels: Philips' live TV app, plus whatever the TV offers for
     * opening a channel (Android TV's live TV app answers "view" on a channel address on every
     * brand). This app is left out, and so are the TV inputs' own services, which tune the picture.
     */
    private fun liveTvPackages(): Set<String> {
        val packages = LinkedHashSet(TV_UI_PACKAGES)
        runCatching {
            val view = android.content.Intent(android.content.Intent.ACTION_VIEW, android.media.tv.TvContract.buildChannelUri(1))
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentActivities(view, 0).mapTo(packages) { it.activityInfo.packageName }
        }.onFailure { android.util.Log.w("ChannelLogos", "Could not look up the live TV app", it) }
        packages.remove(context.packageName)
        // Stopping a tuner input's own package could cut the picture or a recording.
        val manager = context.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
        runCatching { manager?.tvInputList?.map { it.serviceInfo.packageName } }.getOrNull()
            ?.filterNot { it in TV_UI_PACKAGES }
            ?.forEach(packages::remove)
        return packages
    }

    /** The current logos of [ids], and which of them have none or could not be read (see [LogoRead]). */
    fun readLogos(ids: Collection<Long>): LogoRead {
        val logos = HashMap<Long, ByteArray>()
        val none = HashSet<Long>()
        val failed = HashSet<Long>()
        for (batch in ids.chunked(READ_BATCH_SIZE)) {
            val response = withConnection { it.shell(tool("dump " + batch.joinToString(" "))) }
            if (response.exitCode != 0) {
                // The helper stopped part-way: nothing of this batch is trusted, least of all "no logo".
                android.util.Log.w("ChannelLogos", "TvLogoTool dump failed (${response.exitCode}): ${response.errorOutput.take(500)}")
                continue
            }
            val read = LogoRead.parse(response.output, batch)
            logos += read.logos
            none += read.none
            failed += read.failed
        }
        return LogoRead(logos, none, failed)
    }

    /** Leaves [ids] without a logo. Returns the ids that were cleared. */
    fun removeLogos(ids: Collection<Long>): Set<Long> {
        val removed = HashSet<Long>()
        for (batch in ids.chunked(BATCH_SIZE)) {
            val response = withConnection { it.shell(tool("remove " + batch.joinToString(" "))) }
            response.output.lineSequence()
                .filter { it.startsWith("OK ") }
                .mapNotNull { it.removePrefix("OK ").trim().toLongOrNull() }
                .forEach { removed += it }
        }
        if (removed.isNotEmpty()) refreshTvUi()
        return removed
    }

    /**
     * Copies the folder [from] to [to] as the shell user, who may use the TV's shared storage
     * (where this app may not write on newer Android versions). [to] is replaced. Returns whether
     * the copy finished.
     */
    fun copyFolder(from: String, to: String): Boolean {
        val response = withConnection { it.shell("rm -rf '$to' && mkdir -p '$to' && cp -rp '$from'/. '$to'/ && echo copied") }
        return response.output.trim().endsWith("copied")
    }

    /**
     * Copies the file [from] to [to] as the shell user (see [copyFolder]), creating [to]'s folder.
     * Only [to] itself is replaced. Returns whether the copy finished.
     */
    fun copyFile(from: String, to: String): Boolean {
        val response = withConnection { it.shell("mkdir -p '${to.substringBeforeLast('/')}' && cp '$from' '$to' && echo copied") }
        return response.output.trim().endsWith("copied")
    }

    fun exists(path: String): Boolean =
        withConnection { it.shell("[ -e '$path' ] && echo yes") }.output.trim() == "yes"

    /** A folder in this app's storage that the shell user can read and write. */
    fun stagingDirectory(name: String): File =
        File(context.getExternalFilesDir(null) ?: error("No external storage"), name)

    /** Where logos to write are put: app storage the shell user can read. */
    fun logoDirectory(): File =
        File(context.getExternalFilesDir(null) ?: error("No external storage"), "logos").apply { mkdirs() }

    override fun close() {
        runCatching { dadb?.close() }
        dadb = null
    }

    /**
     * Runs [block] on the connection. adbd drops idle or interrupted connections (seen as
     * "Broken pipe"), so a failed attempt is retried once on a fresh connection.
     */
    private fun <T> withConnection(block: (Dadb) -> T): T {
        val current = dadb ?: run { connect(); dadb!! }
        return try {
            block(current)
        } catch (e: IOException) {
            close()
            connect()
            block(dadb!!)
        }
    }

    private fun tool(arguments: String): String =
        "app_process -Djava.class.path=${context.applicationInfo.sourceDir} /system/bin $TOOL_CLASS $arguments"

    /** Ids of the TV's tuner inputs (antenna, cable, satellite); app channels are left out. */
    private fun tunerInputIds(): Set<String> {
        val manager = context.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return emptySet()
        return runCatching {
            manager.tvInputList.filter { it.type == TvInputInfo.TYPE_TUNER }.map { it.id }.toSet()
        }.getOrDefault(emptySet())
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 5555
        const val TOOL_CLASS = "com.berkbb.channellogos.tool.TvLogoTool"
        const val BATCH_SIZE = 40
        // Half of BATCH_SIZE: each entry carries a 64-character digest, and the command line stays as short as before.
        const val WRITE_BATCH_SIZE = 20
        // Logos come back as base64 on stdout (~15 KB each); keep a reply to about 1 MB.
        const val READ_BATCH_SIZE = 60
        // Live TV with its zap bar and channel list on Philips (TP Vision) TVs; unknown names are ignored.
        val TV_UI_PACKAGES = listOf("org.droidtv.playtv")
    }
}
