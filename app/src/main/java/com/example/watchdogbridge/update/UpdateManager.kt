package com.example.watchdogbridge.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.healthconnectbridge.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val sha256: String,
    val releaseUrl: String = "",
)

object UpdateManager {
    private const val GITHUB_LATEST = "https://api.github.com/repos/Skragus/HealthConnectBridge/releases/latest"
    private const val UPDATE_PREFS = "update_state"
    private const val UPDATE_DIR = "updates"
    private const val KEY_AVAILABLE = "available_update_json"
    private const val KEY_NOTIFIED = "notified_version_code"
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun installedVersionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.longVersionCode
    }

    fun installedVersionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"

    fun installedVersionLabel(context: Context): String =
        "${installedVersionName(context)} (${installedVersionCode(context)})"

    fun isUpdateAvailable(context: Context, info: UpdateInfo): Boolean =
        info.packageName == context.packageName && info.versionCode.toLong() > installedVersionCode(context)

    /** Fetches and parses the latest published GitHub release. Returns null when no release exists. */
    internal fun parseReleaseJson(releaseJson: String, manifestJson: String): UpdateInfo {
        val release = JSONObject(releaseJson)
        val assets = release.optJSONArray("assets") ?: throw IOException("Release has no assets")
        val manifestAsset = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name") == "update.json" }
            ?: throw IOException("Latest release is missing update.json")
        val manifest = JSONObject(manifestJson)
        val apkName = manifest.optString("apk")
        if (apkName.isBlank()) throw IOException("update.json has no apk filename")
        val apkAsset = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name") == apkName }
            ?: throw IOException("Release is missing $apkName")
        val notes = release.optString("body").ifBlank { manifest.optString("notes") }
        return UpdateInfo(
            packageName = manifest.optString("packageName", "com.example.watchdogbridge"),
            versionCode = manifest.getInt("versionCode"),
            versionName = manifest.getString("versionName"),
            notes = notes,
            apkUrl = apkAsset.getString("browser_download_url"),
            sha256 = manifest.getString("sha256"),
            releaseUrl = release.optString("html_url"),
        )
    }

    private fun fetchText(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "HealthConnectBridge/${BuildConfig.VERSION_NAME}")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub returned HTTP ${response.code}")
            return response.body?.string() ?: throw IOException("Empty response from $url")
        }
    }

    /** Blocking network call; run on Dispatchers.IO. Returns the latest release info. */
    fun fetchLatest(): UpdateInfo? {
        val releaseJson = try {
            fetchText(GITHUB_LATEST)
        } catch (e: IOException) {
            if (e.message?.contains("HTTP 404") == true) return null else throw e
        }
        val release = JSONObject(releaseJson)
        val assets = release.optJSONArray("assets") ?: throw IOException("Release has no assets")
        val manifestAsset = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name") == "update.json" }
            ?: throw IOException("Latest release is missing update.json")
        val manifestJson = fetchText(manifestAsset.getString("browser_download_url"))
        return parseReleaseJson(releaseJson, manifestJson)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)

    /** Checks GitHub, stores the result, and notifies once per new version. */
    fun checkAndStore(context: Context, notifyIfNewer: Boolean): UpdateInfo? {
        val info = fetchLatest() ?: return null
        val p = prefs(context)
        val available = isUpdateAvailable(context, info)
        if (available) {
            p.edit().putString(KEY_AVAILABLE, serialize(info)).apply()
            val notified = p.getInt(KEY_NOTIFIED, 0)
            if (notifyIfNewer && notified != info.versionCode) {
                com.example.watchdogbridge.util.NotificationUtil.postUpdateAvailableNotification(
                    context, info.versionName
                )
                p.edit().putInt(KEY_NOTIFIED, info.versionCode).apply()
            }
        } else {
            p.edit().remove(KEY_AVAILABLE).apply()
        }
        return info
    }

    fun storedUpdate(context: Context): UpdateInfo? {
        val raw = prefs(context).getString(KEY_AVAILABLE, null) ?: return null
        return try {
            deserialize(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun serialize(info: UpdateInfo): String = JSONObject().apply {
        put("packageName", info.packageName)
        put("versionCode", info.versionCode)
        put("versionName", info.versionName)
        put("notes", info.notes)
        put("apkUrl", info.apkUrl)
        put("sha256", info.sha256)
        put("releaseUrl", info.releaseUrl)
    }.toString()

    private fun deserialize(raw: String): UpdateInfo {
        val j = JSONObject(raw)
        return UpdateInfo(
            packageName = j.optString("packageName", "com.example.watchdogbridge"),
            versionCode = j.getInt("versionCode"),
            versionName = j.getString("versionName"),
            notes = j.optString("notes"),
            apkUrl = j.getString("apkUrl"),
            sha256 = j.getString("sha256"),
            releaseUrl = j.optString("releaseUrl"),
        )
    }

    private fun signerDigests(packageInfo: PackageInfo): Set<String> {
        val signing = packageInfo.signingInfo ?: return emptySet()
        return signing.apkContentsSigners.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /**
     * Downloads the APK, verifies checksum, package ID, version and signing certificate,
     * and returns the verified file. Throws before returning on any mismatch.
     */
    fun downloadAndVerify(context: Context, info: UpdateInfo): File {
        if (info.packageName != context.packageName) throw SecurityException("Update is for another package")
        val installedCode = installedVersionCode(context)
        if (info.versionCode.toLong() <= installedCode) throw SecurityException("Update version is not newer")
        val dir = File(context.filesDir, UPDATE_DIR).apply { mkdirs() }
        val target = File(dir, "update-${info.versionCode}.apk")
        val temp = File(dir, "update-${info.versionCode}.apk.part")
        val request = Request.Builder().url(info.apkUrl)
            .header("User-Agent", "HealthConnectBridge/${BuildConfig.VERSION_NAME}")
            .build()
        val digest = MessageDigest.getInstance("SHA-256")
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("APK download returned HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty APK response")
            body.byteStream().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
        }
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha.equals(info.sha256, ignoreCase = true)) {
            temp.delete()
            throw SecurityException("APK SHA-256 mismatch")
        }
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(temp.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: run { temp.delete(); throw SecurityException("Downloaded file is not a valid APK") }
        if (archive.packageName != context.packageName) {
            temp.delete(); throw SecurityException("Downloaded APK package ID mismatch")
        }
        if (archive.longVersionCode <= installedCode) {
            temp.delete(); throw SecurityException("Downloaded APK is not newer than installed version")
        }
        val archiveCerts = signerDigests(archive)
        val installedCerts = signerDigests(pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES))
        if (archiveCerts.isEmpty() || archiveCerts != installedCerts) {
            temp.delete(); throw SecurityException("Downloaded APK signing certificate does not match installed app")
        }
        val pinned = BuildConfig.EXPECTED_SIGNER_SHA256.lowercase()
        if (!archiveCerts.all { it == pinned }) {
            temp.delete(); throw SecurityException("Downloaded APK signer is not the pinned release signer")
        }
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.delete(); throw IOException("Could not store verified update")
        }
        return target
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** Opens Android's own installer confirmation UI. Never attempts a silent install. */
    fun installApk(context: Context, file: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
