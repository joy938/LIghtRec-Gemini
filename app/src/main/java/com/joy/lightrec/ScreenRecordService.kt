package com.joy.lightrec

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

class ScreenRecordService : Service(), SensorEventListener {

    companion object {
        const val ACTION_START = "com.joy.lightrec.START"
        const val ACTION_STOP = "com.joy.lightrec.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        private const val CH_ID = "lightrec_rec_ch"
        private const val NOTIF_ID = 3001

        @Volatile
        var isRecording = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var startTimeMs = 0L
    private var tempFile: File? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

    // Mode 1: Hardware MediaRecorder (MUTE / MIC)
    private var mediaRecorder: MediaRecorder? = null

    // Mode 2: MediaCodec + MediaMuxer (INTERNAL / BOTH)
    @Volatile private var codecRunning = false
    @Volatile private var muxStarted = false
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var internalRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var drainLatch: CountDownLatch? = null

    private var sensorManager: SensorManager? = null
    private var lastShakeTime = 0L

    private val timerTick = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
            handler.postDelayed(this, 1000L)
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && isRecording && RecStore.isScreenOffStop(this@ScreenRecordService)) {
                stopAndSave()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val f = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenOffReceiver, f, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, f)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAndSave()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data: Intent? = intent.getParcelableExtra(EXTRA_DATA)
            if (code == Activity.RESULT_OK && data != null) {
                startRecording(code, data)
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(timerTick)
        unregisterShake()
        try { unregisterReceiver(screenOffReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startRecording(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        if (proj == null) {
            stopSelf()
            return
        }
        mediaProjection = proj

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        val targetShort = RecStore.getQuality(this)
        val aspect = dm.heightPixels.toFloat() / dm.widthPixels.coerceAtLeast(1).toFloat()
        var outW = if (dm.widthPixels <= dm.heightPixels) targetShort else (targetShort * (dm.widthPixels.toFloat() / dm.heightPixels)).toInt()
        var outH = if (dm.widthPixels <= dm.heightPixels) (targetShort * aspect).toInt() else targetShort
        outW = (outW / 2) * 2
        outH = (outH / 2) * 2

        val fps = RecStore.getFps(this)
        val bitrate = when (targetShort) {
            360 -> 1_800_000
            1080 -> if (fps >= 60) 10_000_000 else 7_500_000
            else -> if (fps >= 60) 6_000_000 else 4_200_000
        }

        tempFile = File(cacheDir, "rec_${System.currentTimeMillis()}.mp4")
        val audioMode = RecStore.getAudioMode(this)

        val ok = if (audioMode == RecStore.AUDIO_MUTE || audioMode == RecStore.AUDIO_MIC) {
            startMediaRecorderPipeline(proj, outW, outH, dm.densityDpi, fps, bitrate, audioMode == RecStore.AUDIO_MIC)
        } else {
            startCodecPipeline(proj, outW, outH, dm.densityDpi, fps, bitrate, audioMode == RecStore.AUDIO_BOTH)
        }

        if (!ok) {
            Toast.makeText(this, "রেকর্ডিং শুরু করা যায়নি (অনুমতি চেক করুন)", Toast.LENGTH_SHORT).show()
            cleanupResources()
            tempFile?.delete()
            tempFile = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        isRecording = true
        startTimeMs = System.currentTimeMillis()
        registerShakeIfEnabled()
        handler.post(timerTick)
    }

    private fun startMediaRecorderPipeline(
        proj: MediaProjection, w: Int, h: Int, dpi: Int, fps: Int, bitrate: Int, withMic: Boolean
    ): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val mr = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            if (withMic) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(tempFile!!.absolutePath)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoSize(w, h)
            mr.setVideoFrameRate(fps)
            mr.setVideoEncodingBitRate(bitrate)
            if (withMic) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(96_000)
                mr.setAudioSamplingRate(44_100)
            }
            mr.prepare()
            virtualDisplay = proj.createVirtualDisplay(
                "LightRec", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                mr.surface, null, null
            )
            mr.start()
            mediaRecorder = mr
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun startCodecPipeline(
        proj: MediaProjection, w: Int, h: Int, dpi: Int, fps: Int, bitrate: Int, includeMic: Boolean
    ): Boolean {
        return try {
            val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            vCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = vCodec.createInputSurface()
            vCodec.start()
            videoCodec = vCodec
            inputSurface = surface

            val sampleRate = 44_100
            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            audioCodec = aCodec

            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val capConfig = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val intRec = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(capConfig)
                .build()

            if (intRec.state != AudioRecord.STATE_INITIALIZED) {
                intRec.release()
                return false
            }
            intRec.startRecording()
            internalRecord = intRec

            var mRec: AudioRecord? = null
            if (includeMic) {
                val r = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
                )
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    r.startRecording()
                    micRecord = r
                    mRec = r
                } else {
                    r.release()
                }
            }

            muxer = MediaMuxer(tempFile!!.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxStarted = false
            codecRunning = true
            val latch = CountDownLatch(2)
            drainLatch = latch

            val muxLock = Any()
            var videoTrack = -1
            var audioTrack = -1

            fun tryStartMuxer() {
                if (!muxStarted && videoTrack >= 0 && audioTrack >= 0) {
                    muxer?.start()
                    muxStarted = true
                }
            }

            virtualDisplay = proj.createVirtualDisplay(
                "LightRec", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, null
            )

            // Separate non-blocking mic ring buffer so mic.read() never stalls internal audio
            val micRing = ByteArray(32_768)
            var micWritePos = 0
            var micReadPos = 0
            var micAvail = 0
            val micLock = Any()

            if (mRec != null) {
                Thread {
                    val tmp = ByteArray(2048)
                    while (codecRunning) {
                        val n = try { mRec.read(tmp, 0, tmp.size) } catch (_: Exception) { -1 }
                        if (n > 0) {
                            synchronized(micLock) {
                                for (i in 0 until n) {
                                    micRing[micWritePos] = tmp[i]
                                    micWritePos = (micWritePos + 1) % micRing.size
                                    if (micAvail < micRing.size) micAvail++
                                    else micReadPos = (micReadPos + 1) % micRing.size
                                }
                            }
                        }
                    }
                }.start()
            }

            // Video drain thread
            Thread {
                val info = MediaCodec.BufferInfo()
                var vBaseUs = -1L
                var lastVideoPtsUs = -1L
                try {
                    while (true) {
                        val idx = try { vCodec.dequeueOutputBuffer(info, 15_000L) } catch (_: Exception) { break }
                        if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            synchronized(muxLock) {
                                if (videoTrack < 0) {
                                    videoTrack = muxer?.addTrack(vCodec.outputFormat) ?: -1
                                    tryStartMuxer()
                                }
                            }
                        } else if (idx >= 0) {
                            val buf = vCodec.getOutputBuffer(idx)
                            if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                synchronized(muxLock) {
                                    if (muxStarted && videoTrack >= 0) {
                                        if (vBaseUs < 0L) vBaseUs = info.presentationTimeUs
                                        var pts = (info.presentationTimeUs - vBaseUs).coerceAtLeast(0L)
                                        if (pts <= lastVideoPtsUs) pts = lastVideoPtsUs + 1L
                                        lastVideoPtsUs = pts
                                        val writeInfo = MediaCodec.BufferInfo().apply {
                                            set(info.offset, info.size, pts, info.flags)
                                        }
                                        buf.position(info.offset)
                                        buf.limit(info.offset + info.size)
                                        try { muxer?.writeSampleData(videoTrack, buf, writeInfo) } catch (_: Exception) {}
                                    }
                                }
                            }
                            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            try { vCodec.releaseOutputBuffer(idx, false) } catch (_: Exception) { break }
                            if (eos) break
                        } else if (!codecRunning && idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            // Keep waiting briefly until EOS arrives after signalEndOfInputStream()
                            continue
                        }
                    }
                } finally {
                    latch.countDown()
                }
            }.start()

            // Audio capture + encode + drain thread
            Thread {
                val chunkBytes = 2048
                val intBuf = ByteArray(chunkBytes)
                val micPull = ByteArray(chunkBytes)
                val mixBuf = ByteArray(chunkBytes)
                val aInfo = MediaCodec.BufferInfo()
                var totalSamples = 0L
                var eosSent = false
                var lastAudioPtsUs = -1L

                try {
                    while (true) {
                        if (codecRunning) {
                            val readInt = try { intRec.read(intBuf, 0, chunkBytes) } catch (_: Exception) { -1 }
                            if (readInt > 0) {
                                val outBytes: ByteArray
                                if (mRec != null) {
                                    var pulled = 0
                                    synchronized(micLock) {
                                        val take = minOf(readInt, micAvail)
                                        for (i in 0 until take) {
                                            micPull[i] = micRing[micReadPos]
                                            micReadPos = (micReadPos + 1) % micRing.size
                                        }
                                        micAvail -= take
                                        pulled = take
                                    }
                                    val pairs = readInt / 2
                                    val micPairs = pulled / 2
                                    for (p in 0 until pairs) {
                                        val s1 = ((intBuf[p * 2 + 1].toInt() shl 8) or (intBuf[p * 2].toInt() and 0xFF)).toShort().toInt()
                                        val s2 = if (p < micPairs) ((micPull[p * 2 + 1].toInt() shl 8) or (micPull[p * 2].toInt() and 0xFF)).toShort().toInt() else 0
                                        val mixed = (s1 + s2).coerceIn(-32768, 32767)
                                        mixBuf[p * 2] = (mixed and 0xFF).toByte()
                                        mixBuf[p * 2 + 1] = ((mixed shr 8) and 0xFF).toByte()
                                    }
                                    outBytes = mixBuf
                                } else {
                                    outBytes = intBuf
                                }

                                val inIdx = try { aCodec.dequeueInputBuffer(10_000L) } catch (_: Exception) { -1 }
                                if (inIdx >= 0) {
                                    val inB = aCodec.getInputBuffer(inIdx)
                                    if (inB != null) {
                                        inB.clear()
                                        val putLen = minOf(readInt, inB.remaining())
                                        inB.put(outBytes, 0, putLen)
                                        val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                                        totalSamples += (putLen / 2)
                                        aCodec.queueInputBuffer(inIdx, 0, putLen, ptsUs, 0)
                                    }
                                }
                            }
                        } else if (!eosSent) {
                            val inIdx = try { aCodec.dequeueInputBuffer(10_000L) } catch (_: Exception) { -1 }
                            if (inIdx >= 0) {
                                val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                                aCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eosSent = true
                            }
                        }

                        var sawEos = false
                        while (true) {
                            val outIdx = try { aCodec.dequeueOutputBuffer(aInfo, 0L) } catch (_: Exception) { -1 }
                            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                synchronized(muxLock) {
                                    if (audioTrack < 0) {
                                        audioTrack = muxer?.addTrack(aCodec.outputFormat) ?: -1
                                        tryStartMuxer()
                                    }
                                }
                            } else if (outIdx >= 0) {
                                val buf = aCodec.getOutputBuffer(outIdx)
                                if (buf != null && aInfo.size > 0 && (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                    synchronized(muxLock) {
                                        if (muxStarted && audioTrack >= 0) {
                                            var pts = aInfo.presentationTimeUs.coerceAtLeast(0L)
                                            if (pts <= lastAudioPtsUs) pts = lastAudioPtsUs + 1L
                                            lastAudioPtsUs = pts
                                            val writeInfo = MediaCodec.BufferInfo().apply {
                                                set(aInfo.offset, aInfo.size, pts, aInfo.flags)
                                            }
                                            buf.position(aInfo.offset)
                                            buf.limit(aInfo.offset + aInfo.size)
                                            try { muxer?.writeSampleData(audioTrack, buf, writeInfo) } catch (_: Exception) {}
                                        }
                                    }
                                }
                                if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawEos = true
                                try { aCodec.releaseOutputBuffer(outIdx, false) } catch (_: Exception) { sawEos = true; break }
                                if (sawEos) break
                            } else {
                                break
                            }
                        }
                        if (sawEos || (!codecRunning && eosSent)) break
                    }
                } finally {
                    latch.countDown()
                }
            }.start()

            true
        } catch (_: Exception) {
            false
        }
    }

    private fun stopAndSave() {
        if (!isRecording) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        isRecording = false
        handler.removeCallbacks(timerTick)
        unregisterShake()

        cleanupResources()

        val savedTemp = tempFile
        if (savedTemp != null && savedTemp.exists() && savedTemp.length() > 1024L) {
            val uri = RecStore.saveFileToMediaStore(this, savedTemp)
            handler.post {
                Toast.makeText(
                    this,
                    if (uri != null) "ভিডিও সেভ হয়েছে (Movies/LightRec)" else "ভিডিও সেভ করতে সমস্যা হয়েছে",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            savedTemp?.delete()
            handler.post {
                Toast.makeText(this, "রেকর্ডিং ডেটা পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupResources() {
        try { mediaRecorder?.stop() } catch (_: Exception) {}
        try { mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null

        // Stop virtual display & signal EOS cleanly before stopping muxer
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        codecRunning = false
        try { videoCodec?.signalEndOfInputStream() } catch (_: Exception) {}
        try { drainLatch?.await(2500L, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        drainLatch = null

        try { internalRecord?.stop() } catch (_: Exception) {}
        try { internalRecord?.release() } catch (_: Exception) {}
        internalRecord = null

        try { micRecord?.stop() } catch (_: Exception) {}
        try { micRecord?.release() } catch (_: Exception) {}
        micRecord = null

        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null

        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null

        if (muxStarted) {
            try { muxer?.stop() } catch (_: Exception) {}
        }
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        muxStarted = false

        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null

        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
    }

    private fun registerShakeIfEnabled() {
        if (!RecStore.isShakeStop(this)) return
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { acc ->
            sensorManager?.registerListener(this, acc, SensorManager.SENSOR_DELAY_UI)
        }
    }

    private fun unregisterShake() {
        try { sensorManager?.unregisterListener(this) } catch (_: Exception) {}
        sensorManager = null
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isRecording || event == null) return
        if (System.currentTimeMillis() - startTimeMs < 2500L) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val gForce = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        if (gForce > 2.35f) {
            val now = System.currentTimeMillis()
            if (now - lastShakeTime < 800L) {
                stopAndSave()
            } else {
                lastShakeTime = now
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun buildNotification(): Notification {
        val elapsed = if (startTimeMs > 0L) RecStore.formatDuration(System.currentTimeMillis() - startTimeMs) else "00:00"
        val stopIntent = Intent(this, ScreenRecordService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CH_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("ভিডিও হচ্ছে  •  $elapsed")
            .setContentText("থামাতে নিচের বাটনে চাপ দিন")
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "⏹ থামান", stopPi).build())
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CH_ID, "স্ক্রিন রেকর্ডিং", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }
}
