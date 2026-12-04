// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

import android.content.Context
import java.io.File

/**
 * Locates the offline data package. It lives outside the APK so a region can
 * be replaced as a unit: /sdcard/Android/data/dev.peleng.app/files/pkg/.
 */
object PackageStore {
    fun dir(ctx: Context): File {
        val external = ctx.getExternalFilesDir(null)
        val ext = File(external, "pkg")
        if (!ext.isDirectory) ext.mkdirs()
        if (ext.isDirectory) return ext
        return File(ctx.filesDir, "pkg")
    }

    fun pmtiles(ctx: Context): File? = file(ctx, "moscow.pmtiles")
    fun placesDb(ctx: Context): File? = file(ctx, "places.db")
    fun walkGraph(ctx: Context): File? = file(ctx, "walk.bin")
    fun metro(ctx: Context): File? = file(ctx, "metro.geojson")
    fun metroLines(ctx: Context): File? = file(ctx, "metro.lines.json")

    private fun file(ctx: Context, name: String): File? {
        val f = File(dir(ctx), name)
        return if (f.isFile) f else null
    }

    fun packageName(ctx: Context): String? {
        val f = File(dir(ctx), "manifest.json")
        if (!f.isFile) return null
        return try {
            org.json.JSONObject(f.readText()).optString("package").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun isInstalled(ctx: Context): Boolean {
        val result = pmtiles(ctx) != null && placesDb(ctx) != null && walkGraph(ctx) != null
        return result
    }
}
