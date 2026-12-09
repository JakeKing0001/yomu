package yomu.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import java.io.File

data class AppRelease(val versionCode: Long, val apkUrl: String, val size: Long)

data class ReadyUpdate(val versionCode: Long, val apk: File)

sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus
    data object UpToDate : UpdateStatus
    data class Downloading(val percent: Int) : UpdateStatus
    data class Ready(val versionCode: Long) : UpdateStatus
    data object Installing : UpdateStatus
    data object Failed : UpdateStatus

    /** Signed with another key than the releases: only a fresh install from them updates it. */
    data object NeedsReinstall : UpdateStatus
}

/**
 * Keeps Yomu up to date from the releases of its GitHub repository, installing quietly while the app is
 * in the background so that an update never closes it during reading.
 */
@Inject
@SingleIn(AppScope::class)
class YomuUpdater(private val context: Context, private val network: NetworkHelper) {

    private var watching = false

    // The periodic check and the one at launch can run together, and would delete each other's download.
    private val lock = Mutex()

    private val _status = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    val status: StateFlow<UpdateStatus> = _status.asStateFlow()

    val installedVersion: Long get() = BuildConfig.VERSION_CODE.toLong()

    /** The newest published build, or null when there's none newer than this one. */
    suspend fun newer(): AppRelease? = withContext(Dispatchers.IO) {
        // The normal release channel requires Android 8 (API 26).
        // Do not offer an incompatible update to experimental Android 7 builds.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            _status.value = UpdateStatus.UpToDate
            return@withContext null
        }
        _status.value = UpdateStatus.Checking
        val text = network.client.newCall(GET(RELEASES, HEADERS)).await().use { response ->
            check(response.isSuccessful) { "Release list failed with ${response.code}" }
            response.body.string()
        }
        val release = newestRelease(text, Build.SUPPORTED_ABIS.toList())?.takeIf { it.versionCode > installedVersion }
        if (release == null) _status.value = UpdateStatus.UpToDate
        release
    }

    /** The newer build, downloaded, or null when this one is the newest. */
    suspend fun prepare(): ReadyUpdate? = lock.withLock {
        newer()?.let { release -> ReadyUpdate(release.versionCode, download(release)) }
    }

    /**
     * Whether Android will take [apk] as an update of this copy. A copy built elsewhere, such as by the
     * repository's test builds, is signed with another key and every update would be refused.
     */
    fun isSignedLikeThisApp(apk: File): Boolean {
        val packageManager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        // When the archive can't be read, Android itself decides at install time.
        val update = packageManager.getPackageArchiveInfo(apk.path, flags)?.let(::signers)?.takeIf { it.isNotEmpty() }
            ?: return true
        return update == signers(packageManager.getPackageInfo(context.packageName, flags))
    }

    fun needsReinstall() {
        _status.value = UpdateStatus.NeedsReinstall
    }

    private fun signers(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures.orEmpty().mapTo(HashSet()) { it.toCharsString() }
    }

    fun failed() {
        _status.value = UpdateStatus.Failed
    }

    /** The apk on the device; a download that broke off is started again. */
    suspend fun download(release: AppRelease): File = withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "yomu_update").apply { mkdirs() }
        val target = File(folder, "yomu-${release.versionCode}.apk")
        if (target.length() == release.size && release.size > 0) {
            _status.value = UpdateStatus.Ready(release.versionCode)
            return@withContext target
        }
        folder.listFiles()?.forEach(File::delete)
        val partial = File(folder, "download.part")
        _status.value = UpdateStatus.Downloading(0)
        network.client.newCall(GET(release.apkUrl)).await().use { response ->
            check(response.isSuccessful) { "Update download failed with ${response.code}" }
            val total = response.body.contentLength().takeIf { it > 0 } ?: release.size
            partial.outputStream().use { output ->
                response.body.byteStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 8)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0) _status.value = UpdateStatus.Downloading((copied * 100 / total).toInt())
                    }
                }
            }
        }
        check(partial.renameTo(target)) { "Couldn't keep the downloaded update" }
        _status.value = UpdateStatus.Ready(release.versionCode)
        target
    }

    fun isInForeground(): Boolean {
        return ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    /**
     * Since Android 12 an app may update itself without asking, once it installed the version being
     * replaced; the first time, or on older Android, the system shows its confirmation instead.
     */
    fun install(update: ReadyUpdate) {
        val apk = update.apk
        _status.value = UpdateStatus.Installing
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("yomu.apk", 0, apk.length()).use { output ->
                apk.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            val callback = PendingIntent.getBroadcast(
                context,
                sessionId,
                Intent(context, UpdateInstallReceiver::class.java)
                    .putExtra(UpdateInstallReceiver.EXTRA_VERSION, update.versionCode),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(callback.intentSender)
        }
    }

    /** An update found while reading waits for the moment the app is left. */
    fun watchBackground() {
        if (watching) return
        watching = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    UpdateWorker.runOnce(context)
                }
            },
        )
    }

    companion object {
        private const val REPOSITORY = "JakeKing0001/yomu"
        private const val RELEASES = "https://api.github.com/repos/$REPOSITORY/releases?per_page=20"
        const val RELEASES_PAGE = "https://github.com/$REPOSITORY/releases"
        private const val TAG_PREFIX = "android-v"
        private val HEADERS = Headers.headersOf("Accept", "application/vnd.github+json", "User-Agent", "Yomu")

        /** The highest android-v<code> release with an apk for one of the device's ABIs. */
        fun newestRelease(text: String, abis: List<String>): AppRelease? {
            val releases = Json.parseToJsonElement(text) as? JsonArray ?: return null
            return releases.mapNotNull { element ->
                val release = element as? JsonObject ?: return@mapNotNull null
                if (release["draft"]?.jsonPrimitive?.contentOrNull == "true") return@mapNotNull null
                val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val code = tag.removePrefix(TAG_PREFIX).takeIf { tag.startsWith(TAG_PREFIX) }?.toLongOrNull()
                    ?: return@mapNotNull null
                val assets = (release["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val asset = abis.firstNotNullOfOrNull { abi ->
                    assets.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == "yomu-$abi.apk" }
                } ?: assets.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == "yomu-universal.apk" }
                    ?: return@mapNotNull null
                val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                AppRelease(code, url, asset["size"]?.jsonPrimitive?.longOrNull ?: 0)
            }.maxByOrNull { it.versionCode }
        }
    }
}
