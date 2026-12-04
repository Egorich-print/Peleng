// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

import android.content.Context
import android.net.Uri
import dev.peleng.app.log.PelengLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Installs a region package from a zip chosen through the system file picker.
 *
 * Expected entries (basenames): manifest.json, moscow.pmtiles, places.db,
 * walk.bin. Sizes and SHA-256 are verified against manifest.json before the
 * live package is replaced. The old package stays in `pkg.old` until the new
 * one is in place, so a failed import does not destroy a working map.
 */
object PackageInstaller {
    private val REQUIRED = listOf("manifest.json", "moscow.pmtiles", "places.db", "walk.bin")
    private val OPTIONAL = listOf("metro.geojson", "metro.lines.json")
    private val ALL = REQUIRED + OPTIONAL

    data class Info(val name: String, val bbox: String, val bytes: Long)

    suspend fun install(ctx: Context, uri: Uri, progress: (Float, String) -> Unit): Result<Info> =
        withContext(Dispatchers.IO) {
            try {
                val input = ctx.contentResolver.openInputStream(uri)
                    ?: return@withContext Result.failure(IllegalArgumentException("не удалось открыть файл"))
                input.use { stream -> installFromStream(ctx, stream, progress) }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun installFromFile(ctx: Context, file: File, progress: (Float, String) -> Unit): Result<Info> =
        withContext(Dispatchers.IO) {
            try {
                file.inputStream().use { stream -> installFromStream(ctx, stream, progress) }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun installFromStream(
        ctx: Context,
        input: InputStream,
        progress: (Float, String) -> Unit,
    ): Result<Info> {
        val pkgDir = PackageStore.dir(ctx)
        val parent = pkgDir.parentFile
            ?: return Result.failure(IllegalStateException("нет каталога пакета"))
        val tmp = File(parent, "pkg-import")
        val old = File(parent, "pkg.old")
        if (tmp.exists()) tmp.deleteRecursively()
        if (!tmp.mkdirs()) return Result.failure(IllegalStateException("не удалось создать " + tmp))

        var seen = 0
        val names = ArrayList<String>(6)
        try {
            ZipInputStream(input.buffered(1 shl 20)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val base = entry.name.substringAfterLast('/')
                    if (!entry.isDirectory && names.size < 6) names.add(base)
                    if (!entry.isDirectory && base in ALL) {
                        FileOutputStream(File(tmp, base)).use { out ->
                            zip.copyTo(out, 1 shl 20)
                        }
                        seen++
                        progress(seen / 6f * 0.7f, "РАСПАКОВКА " + seen + "/6")
                    }
                    zip.closeEntry()
                }
            }
            for (name in REQUIRED) {
                if (!File(tmp, name).isFile) {
                    val message = if (name == "manifest.json") {
                        "В ZIP НЕТ manifest.json — ЭТО НЕ ПАКЕТ ПЕЛЕНГА"
                    } else {
                        "в zip нет " + name
                    }
                    throw IllegalArgumentException(message)
                }
            }

            val manifest = JSONObject(File(tmp, "manifest.json").readText())
            val files = manifest.optJSONObject("files")
                ?: throw IllegalArgumentException("в manifest.json нет files")
            var total = 0L
            var checked = 0
            for (name in ALL.distinct()) {
                if (name == "manifest.json") continue
                val f = File(tmp, name)
                val meta = files.optJSONObject(name)
                if (!f.isFile) {
                    if (name in REQUIRED || meta != null) {
                        throw IllegalArgumentException("в zip нет " + name)
                    }
                    continue
                }
                if (meta == null) {
                    throw IllegalArgumentException("в manifest.json нет " + name)
                }
                val expectedBytes = meta.optLong("bytes", -1)
                if (expectedBytes < 0 || f.length() != expectedBytes) {
                    throw IllegalArgumentException("размер " + name + " не совпадает")
                }
                val expectedSha = meta.optString("sha256")
                val actualSha = sha256(f)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IllegalArgumentException("SHA-256 " + name + " не совпадает")
                }
                total += f.length()
                checked++
                progress(0.7f + checked / 5f * 0.29f, "ПРОВЕРКА " + name)
            }

            if (old.exists()) old.deleteRecursively()
            if (pkgDir.exists() && !pkgDir.renameTo(old)) {
                throw IllegalStateException("не удалось отложить старый пакет")
            }
            if (!tmp.renameTo(pkgDir)) {
                old.renameTo(pkgDir)
                throw IllegalStateException("не удалось поставить новый пакет")
            }
            old.deleteRecursively()
            progress(1f, "ГОТОВО")
            val bbox = manifest.optJSONArray("bbox")?.let { a ->
                (0 until a.length()).joinToString(", ") { a.optDouble(it).toString() }
            } ?: ""
            return Result.success(Info(manifest.optString("package", "package"), bbox, total))
        } catch (e: Exception) {
            PelengLog.log(
                "PKG",
                "zip entries=" + names.joinToString(",") + " err=" + (e.message ?: e.toString()),
            )
            tmp.deleteRecursively()
            return Result.failure(e)
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { b -> "%02x".format(b) }
    }
}
