package com.esesemdi.callsave

import android.content.Context
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File

object Prefs {
    private const val NAME = "callsave"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun autoRecord(ctx: Context): Boolean = sp(ctx).getBoolean("auto_record", true)
    fun setAutoRecord(ctx: Context, on: Boolean) = sp(ctx).edit().putBoolean("auto_record", on).apply()

    fun audioSource(ctx: Context): Int =
        sp(ctx).getInt("audio_source", MediaRecorder.AudioSource.VOICE_RECOGNITION)

    fun setAudioSource(ctx: Context, source: Int) = sp(ctx).edit().putInt("audio_source", source).apply()
}

object AudioSources {
    val all: List<Pair<Int, String>> = listOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION to "Voice recognition (default)",
        MediaRecorder.AudioSource.MIC to "Microphone",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION to "Voice communication",
        MediaRecorder.AudioSource.CAMCORDER to "Camcorder",
        MediaRecorder.AudioSource.UNPROCESSED to "Unprocessed",
        MediaRecorder.AudioSource.VOICE_CALL to "Voice call (both sides, usually blocked)",
    )

    fun label(source: Int): String =
        all.firstOrNull { it.first == source }?.second?.substringBefore(" (") ?: "Unknown"
}

data class Recording(
    val file: File,
    val start: Long,
    val durationMs: Long,
    val number: String?,
    val name: String?,
    val incoming: Boolean?,
    val source: Int,
    val peak: Int,
) {
    val displayName: String
        get() = name?.takeIf { it.isNotBlank() } ?: number?.takeIf { it.isNotBlank() } ?: "Unknown caller"

    /** True when the recorder heard essentially nothing for the whole call. */
    val silent: Boolean
        get() = peak in 0..150
}

object RecordingStore {
    /** Bumped whenever recordings are added, updated or removed. */
    val changes = MutableStateFlow(0)

    fun notifyChanged() {
        changes.value = changes.value + 1
    }

    fun dir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "recordings").apply { mkdirs() }
    }

    private fun metaFile(audio: File) = File(audio.parentFile, audio.nameWithoutExtension + ".json")

    fun writeMeta(rec: Recording) {
        val json = JSONObject()
            .put("start", rec.start)
            .put("durationMs", rec.durationMs)
            .put("number", rec.number ?: JSONObject.NULL)
            .put("name", rec.name ?: JSONObject.NULL)
            .put("incoming", rec.incoming ?: JSONObject.NULL)
            .put("source", rec.source)
            .put("peak", rec.peak)
        metaFile(rec.file).writeText(json.toString())
    }

    private fun read(audio: File): Recording {
        val meta = metaFile(audio)
        if (meta.exists()) {
            try {
                val j = JSONObject(meta.readText())
                return Recording(
                    file = audio,
                    start = j.optLong("start", audio.lastModified()),
                    durationMs = j.optLong("durationMs", 0L),
                    number = if (j.isNull("number")) null else j.optString("number"),
                    name = if (j.isNull("name")) null else j.optString("name"),
                    incoming = if (j.isNull("incoming")) null else j.optBoolean("incoming"),
                    source = j.optInt("source", -1),
                    peak = j.optInt("peak", -1),
                )
            } catch (_: Exception) {
            }
        }
        return Recording(audio, audio.lastModified(), 0L, null, null, null, -1, -1)
    }

    fun list(ctx: Context): List<Recording> =
        (dir(ctx).listFiles { f -> f.isFile && f.extension == "m4a" && f.length() > 0 } ?: emptyArray())
            .map { read(it) }
            .sortedByDescending { it.start }

    fun delete(rec: Recording) {
        rec.file.delete()
        metaFile(rec.file).delete()
        notifyChanged()
    }
}
