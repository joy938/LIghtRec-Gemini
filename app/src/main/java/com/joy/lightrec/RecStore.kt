package com.joy.lightrec

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class VideoItem(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long
)

object RecStore {
    private const val PREF = "lightrec_prefs"

    const val AUDIO_MIC = 0
    const val AUDIO_INTERNAL = 1
    const val AUDIO_BOTH = 2
    const val AUDIO_MUTE = 3

    const val QUAL_360 = 360
    const val QUAL_720 = 720
    const val QUAL_1080 = 1080

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun getAudioMode(ctx: Context): Int = prefs(ctx).getInt("audio_mode", AUDIO_MIC)
    fun setAudioMode(ctx: Context, v: Int) = prefs(ctx).edit().putInt("audio_mode", v).apply()

    fun getQuality(ctx: Context): Int = prefs(ctx).getInt("quality", QUAL_720)
    fun setQuality(ctx: Context, v: Int) = prefs(ctx).edit().putInt("quality", v).apply()

    fun getFps(ctx: Context): Int = prefs(ctx).getInt("fps", 30)
    fun setFps(ctx: Context, v: Int) = prefs(ctx).edit().putInt("fps", v).apply()

    fun isShakeStop(ctx: Context): Boolean = prefs(ctx).getBoolean("shake_stop", false)
    fun setShakeStop(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("shake_stop", v).apply()

    fun isScreenOffStop(ctx: Context): Boolean = prefs(ctx).getBoolean("screen_off_stop", true)
    fun setScreenOffStop(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("screen_off_stop", v).apply()

    fun saveFileToMediaStore(ctx: Context, tempFile: File, prefix: String = "LightRec"): Uri? {
        if (!tempFile.exists() || tempFile.length() == 0L) return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${prefix}_$stamp.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/LightRec")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempFile).use { inp ->
                    inp.copyTo(out)
                }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            return null
        } finally {
            tempFile.delete()
        }
    }

    fun listVideos(ctx: Context): List<VideoItem> {
        val list = ArrayList<VideoItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE
        )
        val sel = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("%LightRec%")
        val sort = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        try {
            ctx.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection, sel, args, sort
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    list.add(
                        VideoItem(
                            uri = uri,
                            name = c.getString(nameCol) ?: "Video.mp4",
                            durationMs = c.getLong(durCol),
                            sizeBytes = c.getLong(sizeCol)
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun trimVideo(ctx: Context, srcUri: Uri, startSec: Int, endSec: Int): Boolean {
        val tempOut = File(ctx.cacheDir, "trim_${System.currentTimeMillis()}.mp4")
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            ctx.contentResolver.openFileDescriptor(srcUri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
            } ?: return false

            muxer = MediaMuxer(tempOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = HashMap<Int, Int>()
            var maxBufSize = 256 * 1024

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val outIdx = muxer.addTrack(fmt)
                    trackMap[i] = outIdx
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val sz = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (sz > maxBufSize) maxBufSize = sz
                    }
                }
            }

            if (trackMap.isEmpty()) return false
            val startUs = startSec * 1_000_000L
            val endUs = endSec * 1_000_000L

            muxer.start()
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val buf = ByteBuffer.allocate(maxBufSize)
            val info = MediaCodec.BufferInfo()
            var basePtsUs = -1L

            while (true) {
                info.offset = 0
                info.size = extractor.readSampleData(buf, 0)
                if (info.size < 0) break
                val pts = extractor.sampleTime
                if (pts > endUs) break
                val trackIdx = extractor.sampleTrackIndex
                val outIdx = trackMap[trackIdx]
                if (outIdx != null && pts >= startUs - 500_000L) {
                    if (basePtsUs < 0) basePtsUs = pts
                    info.presentationTimeUs = (pts - basePtsUs).coerceAtLeast(0L)
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(outIdx, buf, info)
                }
                extractor.advance()
            }

            muxer.stop()
            muxer.release()
            muxer = null
            saveFileToMediaStore(ctx, tempOut, "LightRec_Trim") != null
        } catch (_: Exception) {
            tempOut.delete()
            false
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    fun formatDuration(ms: Long): String {
        val sec = (ms / 1000L).toInt().coerceAtLeast(0)
        val m = sec / 60
        val s = sec % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    fun formatSize(bytes: Long): String {
        val mb = bytes / (1024f * 1024f)
        return if (mb >= 1f) String.format(Locale.US, "%.1f MB", mb)
        else "${(bytes / 1024L).coerceAtLeast(1)} KB"
    }
}
