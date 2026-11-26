package com.marcus.kmmapper.core

import android.content.Context
import com.google.gson.GsonBuilder
import java.io.File

/** Simple file backed store: one JSON file per target package. */
object ProfileStore {

    private val gson = GsonBuilder().setPrettyPrinting().serializeNulls().create()

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, "profiles").apply { if (!exists()) mkdirs() }

    fun fileOf(ctx: Context, packageName: String): File =
        File(dir(ctx), "$packageName.json")

    fun load(ctx: Context, packageName: String): Profile? {
        val f = fileOf(ctx, packageName)
        if (!f.exists()) return null
        return try {
            gson.fromJson(f.readText(), Profile::class.java)
        } catch (t: Throwable) {
            null
        }
    }

    fun save(ctx: Context, profile: Profile) {
        runCatching { fileOf(ctx, profile.packageName).writeText(gson.toJson(profile)) }
    }

    fun delete(ctx: Context, packageName: String) {
        runCatching { fileOf(ctx, packageName).delete() }
    }

    fun list(ctx: Context): List<Profile> {
        val files = dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { f ->
            runCatching { gson.fromJson(f.readText(), Profile::class.java) }.getOrNull()
        }.sortedBy { it.appLabel }
    }

    fun exists(ctx: Context, packageName: String): Boolean = fileOf(ctx, packageName).exists()

    fun exportJson(profile: Profile): String = gson.toJson(profile)

    fun importJson(json: String): Profile? = runCatching {
        gson.fromJson(json, Profile::class.java)
    }.getOrNull()
}
