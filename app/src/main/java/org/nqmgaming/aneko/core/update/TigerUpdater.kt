package org.nqmgaming.aneko.core.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.nqmgaming.aneko.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tiger patch updater.
 *
 * The patched app is rebuilt by a GitHub Actions workflow (tiger-repatch.yml) in [BuildConfig.PATCH_REPO]:
 * it watches the official ANeko releases, merges each new official version, re-applies the patch,
 * and publishes a release tagged "tiger-<versionCode>" with an "aneko-tiger.apk" asset.
 * This class checks both sides and installs the newest patched build.
 */
object TigerUpdater {

    data class PatchedRelease(val versionCode: Int, val versionName: String, val apkUrl: String)

    data class CheckResult(
        val officialVersion: String?,
        val patched: PatchedRelease?,
    ) {
        val patchedUpdateAvailable: Boolean
            get() = patched != null && patched.versionCode > BuildConfig.VERSION_CODE

        /** Official app has a newer version than the one this build was patched from. */
        val officialAhead: Boolean
            get() = officialVersion != null &&
                compareVersions(officialVersion, BuildConfig.UPSTREAM_VERSION) > 0
    }

    val repatchUrl: String
        get() = "https://github.com/${BuildConfig.PATCH_REPO}/actions/workflows/tiger-repatch.yml"

    suspend fun check(): CheckResult = withContext(Dispatchers.IO) {
        val official = runCatching {
            JSONObject(getText(latestReleaseUrl(BuildConfig.UPSTREAM_REPO)))
                .optString("tag_name").trim().removePrefix("v").removePrefix("V")
                .ifBlank { null }
        }.getOrNull()

        val patched = runCatching {
            val json = JSONObject(getText(latestReleaseUrl(BuildConfig.PATCH_REPO)))
            val code = json.optString("tag_name").removePrefix("tiger-").toInt()
            val assets = json.getJSONArray("assets")
            var apkUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url")
                    break
                }
            }
            PatchedRelease(
                versionCode = code,
                versionName = json.optString("name").ifBlank { "build $code" },
                apkUrl = requireNotNull(apkUrl) { "Release has no APK" },
            )
        }.getOrNull()

        if (official == null && patched == null) {
            throw IllegalStateException("Couldn't reach GitHub. Check your internet connection.")
        }
        CheckResult(official, patched)
    }

    /** Downloads the APK into the cache folder, reporting progress 0..1 (or -1 if unknown). */
    suspend fun download(
        context: Context,
        release: PatchedRelease,
        onProgress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "tiger-update").apply { deleteRecursively(); mkdirs() }
        val out = File(dir, "aneko-tiger.apk")
        val connection = openFollowingRedirects(release.apkUrl)
        try {
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                out.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        onProgress(if (total > 0) done.toFloat() / total else -1f)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        out
    }

    /** True if Android lets this app open the installer; otherwise call [openInstallPermissionSettings]. */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri()
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    // ---------------------------------------------------------------------------------------

    private fun latestReleaseUrl(repo: String) = "https://api.github.com/repos/$repo/releases/latest"

    private fun getText(url: String): String {
        val connection = openFollowingRedirects(url, accept = "application/vnd.github+json")
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${connection.responseCode} from $url")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** GitHub download links redirect to another host, so follow redirects by hand. */
    private fun openFollowingRedirects(start: String, accept: String? = null): HttpURLConnection {
        var url = start
        repeat(6) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "ANeko-Tiger/${BuildConfig.VERSION_NAME}")
                if (accept != null) setRequestProperty("Accept", accept)
            }
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                url = URL(URL(url), requireNotNull(location) { "Redirect without location" }).toString()
            } else {
                return connection
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    /** Compares versions like "2.4.5" and "2.10.0". Returns >0 if [a] is newer. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val pa = parts(a)
        val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val diff = pa.getOrElse(i) { 0 } - pb.getOrElse(i) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }
}
