// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.log

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import dev.peleng.app.data.PackageStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * On-device diagnostic log. Everything stays in app-private storage until the
 * user exports a ZIP; nothing is sent anywhere.
 *
 * Two files are written: app.log (events, fixes, gate, search, routes) and
 * sensors.log (raw IMU). Each rotates at 2 MB into *.1.log, so the whole set
 * stays under ~8 MB.
 */
object PelengLog {
    private const val MAX_BYTES = 2_000_000L
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).apply {
        timeZone = TimeZone.getDefault()
    }

    private var dir: File? = null
    private var appFile: File? = null
    private var sensorFile: File? = null

    @Synchronized
    fun init(ctx: Context) {
        if (dir != null) return
        val d = File(ctx.filesDir, "logs")
        d.mkdirs()
        dir = d
        appFile = File(d, "app.log")
        sensorFile = File(d, "sensors.log")
        log("BOOT", deviceInfo(ctx))
    }

    @Synchronized
    fun log(tag: String, message: String) {
        val f = appFile ?: return
        val text = message.replace('\n', ' ').take(4000)
        append(f, stamp.format(Date()) + " " + tag + " " + text + "\n")
        Log.d("Peleng/" + tag, text.take(3500))
    }

    @Synchronized
    fun sensor(message: String) {
        val f = sensorFile ?: return
        append(f, stamp.format(Date()) + " IMU " + message.replace('\n', ' ') + "\n")
    }

    private fun append(file: File, line: String) {
        try {
            if (file.length() > MAX_BYTES) {
                val backup = File(file.parentFile, file.name.substringBeforeLast('.') + ".1.log")
                if (backup.exists()) backup.delete()
                file.renameTo(backup)
            }
            FileOutputStream(file, true).use { it.write(line.toByteArray()) }
        } catch (_: Exception) {
            // Logging must never break navigation.
        }
    }

    fun median(values: List<Double>): String {
        if (values.isEmpty()) return "NA"
        val sorted = values.sorted()
        return String.format(Locale.US, "%.1f", sorted[sorted.size / 2])
    }

    /** Writes a ZIP with both logs and device/package details. */
    @Synchronized
    fun export(ctx: Context): Result<File> {
        return try {
            val d = dir ?: return Result.failure(IllegalStateException("ЛОГ НЕ ИНИЦИАЛИЗИРОВАН"))
            val name = "peleng-logs-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".zip"
            log("LOG", "export -> " + name)
            val device = File(d, "device.txt")
            device.writeText(deviceInfo(ctx) + "\n\n" + packageInfo(ctx))
            val files = listOf("app.log", "app.1.log", "sensors.log", "sensors.1.log", "device.txt")
                .map { File(d, it) }
                .filter { it.isFile }
            if (files.isEmpty()) return Result.failure(IllegalStateException("ЛОГИ ПУСТЫ"))

            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Peleng")
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return Result.failure(IllegalStateException("НЕТ ДОСТУПА К ЗАГРУЗКАМ"))
                resolver.openOutputStream(uri)?.use { out -> zip(files, out) }
                    ?: return Result.failure(IllegalStateException("НЕ УДАЛОСЬ ОТКРЫТЬ ЗАГРУЗКИ"))
                Result.success(File("Download/Peleng/" + name))
            } else {
                val target = File(ctx.getExternalFilesDir("exports"), name)
                target.parentFile?.mkdirs()
                target.outputStream().use { out -> zip(files, out) }
                Result.success(target)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun zip(files: List<File>, out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            for (f in files) {
                zip.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    fun deviceInfo(ctx: Context): String {
        val version = try {
            val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) {
                p.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                p.versionCode.toLong()
            }
            p.versionName + " (" + code + ")"
        } catch (_: Exception) {
            "?"
        }
        return "APP=" + version +
            " MODEL=" + Build.MANUFACTURER + " " + Build.MODEL +
            " ANDROID=" + Build.VERSION.RELEASE + " API=" + Build.VERSION.SDK_INT +
            " ABI=" + Build.SUPPORTED_ABIS.joinToString(",") +
            " FINE=" + granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION) +
            " COARSE=" + granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) +
            " NOTIF=" + granted(ctx, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun granted(ctx: Context, permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun packageInfo(ctx: Context): String {
        val dir = PackageStore.dir(ctx)
        val sb = StringBuilder("PACKAGE=" + dir.absolutePath)
        for (name in listOf("manifest.json", "moscow.pmtiles", "places.db", "walk.bin", "metro.geojson")) {
            val f = File(dir, name)
            sb.append(' ').append(name).append('=')
            if (f.isFile) sb.append(f.length()) else sb.append("MISSING")
        }
        val manifest = File(dir, "manifest.json")
        if (manifest.isFile) {
            sb.append('\n').append(manifest.readText().take(600))
        }
        return sb.toString()
    }
}
