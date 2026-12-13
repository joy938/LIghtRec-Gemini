package com.joy.lightrec

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private companion object {
        const val REQ_PERM = 100
        const val REQ_CAST = 101
    }


    private var isLightTheme = false
    private fun cPage() = if (isLightTheme) "#F8FAFC" else "#0B1320"
    private fun cCard() = if (isLightTheme) "#FFFFFF" else "#131E30"
    private fun cSub() = if (isLightTheme) "#F1F5F9" else "#0F172A"
    private fun cStroke() = if (isLightTheme) "#CBD5E1" else "#24324A"
    private fun cRowStroke() = if (isLightTheme) "#CBD5E1" else "#1E293B"
    private fun cText() = if (isLightTheme) "#0F172A" else "#F8FAFC"
    private fun cSubText() = if (isLightTheme) "#475569" else "#94A3B8"
    private fun cChipBg() = if (isLightTheme) "#E2E8F0" else "#1E293B"
    private fun cChipTxt() = if (isLightTheme) "#1E293B" else "#E2E8F0"
    private fun cTrimTxt() = if (isLightTheme) "#0284C7" else "#38BDF8"
    private fun cRedSoft() = if (isLightTheme) "#FEE2E2" else "#450A0A"
    private fun cRedTxt() = if (isLightTheme) "#DC2626" else "#FCA5A5"

    private fun toggleTheme() {
        getSharedPreferences("theme_prefs", Context.MODE_PRIVATE).edit().putBoolean("is_light", !isLightTheme).apply()
        recreate()
    }

    private lateinit var audioButtons: List<Button>
    private lateinit var qualButtons: List<Button>
    private lateinit var fpsButtons: List<Button>
    private lateinit var btnShakeToggle: Button
    private lateinit var btnScreenOffToggle: Button
    private lateinit var btnStartRec: Button
    private lateinit var videoListContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        isLightTheme = getSharedPreferences("theme_prefs", Context.MODE_PRIVATE).getBoolean("is_light", false)
        setTheme(if (isLightTheme) android.R.style.Theme_DeviceDefault_Light_NoActionBar else android.R.style.Theme_DeviceDefault_NoActionBar)
        super.onCreate(savedInstanceState)
        buildUi()
        refreshControls()
        renderVideos()
    }

    override fun onResume() {
        super.onResume()
        refreshControls()
        renderVideos()
    }

    private fun startRecordFlow() {
        if (ScreenRecordService.isRecording) {
            startService(Intent(this, ScreenRecordService::class.java).apply { action = ScreenRecordService.ACTION_STOP })
            btnStartRec.text = "● ভিডিও শুরু করুন"
            return
        }

        val perms = ArrayList<String>()
        val audio = RecStore.getAudioMode(this)
        if (audio != RecStore.AUDIO_MUTE &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (perms.isNotEmpty()) {
            requestPermissions(perms.toTypedArray(), REQ_PERM)
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAST)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                startRecordFlow()
            } else {
                Toast.makeText(this, "অনুমতি ছাড়া রেকর্ড করা যাবে না", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAST && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_START
                putExtra(ScreenRecordService.EXTRA_CODE, resultCode)
                putExtra(ScreenRecordService.EXTRA_DATA, data)
            }
            startForegroundService(svc)
            // Immediately take user out of the app when recording begins
            moveTaskToBack(true)
        }
    }

    private fun refreshControls() {
        val aMode = RecStore.getAudioMode(this)
        val aModes = listOf(RecStore.AUDIO_MIC, RecStore.AUDIO_INTERNAL, RecStore.AUDIO_BOTH, RecStore.AUDIO_MUTE)
        audioButtons.forEachIndexed { idx, b ->
            val act = aModes[idx] == aMode
            b.background = roundBg(if (act) "#0284C7" else "#0F172A", 10, if (act) "#38BDF8" else "#334155")
            b.setTextColor(Color.parseColor(if (act) "#FFFFFF" else "#94A3B8"))
        }

        val q = RecStore.getQuality(this)
        val quals = listOf(RecStore.QUAL_360, RecStore.QUAL_720, RecStore.QUAL_1080)
        qualButtons.forEachIndexed { idx, b ->
            val act = quals[idx] == q
            b.background = roundBg(if (act) "#0284C7" else "#0F172A", 10, if (act) "#38BDF8" else "#334155")
            b.setTextColor(Color.parseColor(if (act) "#FFFFFF" else "#94A3B8"))
        }

        val fps = RecStore.getFps(this)
        val fpsList = listOf(30, 60)
        fpsButtons.forEachIndexed { idx, b ->
            val act = fpsList[idx] == fps
            b.background = roundBg(if (act) "#0284C7" else "#0F172A", 10, if (act) "#38BDF8" else "#334155")
            b.setTextColor(Color.parseColor(if (act) "#FFFFFF" else "#94A3B8"))
        }

        val sOn = RecStore.isShakeStop(this)
        btnShakeToggle.text = if (sOn) "ফোন ঝাঁকালে ভিডিও থামবে: চালু" else "ফোন ঝাঁকালে ভিডিও থামবে: বন্ধ"
        btnShakeToggle.background = roundBg(if (sOn) "#059669" else "#1E293B", 12)

        val offOn = RecStore.isScreenOffStop(this)
        btnScreenOffToggle.text = if (offOn) "স্ক্রিন অফ করলে অটো থামবে: চালু" else "স্ক্রিন অফ করলে অটো থামবে: বন্ধ"
        btnScreenOffToggle.background = roundBg(if (offOn) "#059669" else cChipBg(), 12)
        btnScreenOffToggle.setTextColor(Color.parseColor(if (offOn) "#FFFFFF" else cChipTxt()))

        btnStartRec.text = if (ScreenRecordService.isRecording) "⏹ রেকর্ডিং থামান" else "● ভিডিও শুরু করুন"
        btnStartRec.background = roundBg(if (ScreenRecordService.isRecording) "#991B1B" else "#DC2626", 16)
    }

    private fun renderVideos() {
        videoListContainer.removeAllViews()
        val list = RecStore.listVideos(this)
        if (list.isEmpty()) {
            videoListContainer.addView(makeText("এখনো কোনো স্ক্রিন রেকর্ড নেই।", 12f, "#64748B"))
            return
        }
        for (v in list) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg(cSub(), 12, cRowStroke())
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            card.addView(makeText(v.name, 13f, cText(), bold = true))
            card.addView(makeText("${RecStore.formatDuration(v.durationMs)}  •  ${RecStore.formatSize(v.sizeBytes)}", 11.5f, cSubText()).apply {
                setPadding(0, dp(2), 0, dp(8))
            })

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(miniBtn("▶ প্লে", "#0284C7", "#FFFFFF") {
                try {
                    val i = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(v.uri, "video/mp4")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(i)
                } catch (_: Exception) {
                    Toast.makeText(this, "প্লেয়ার পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
                }
            })
            row.addView(miniBtn("✂ ট্রিম", cChipBg(), cTrimTxt()) { showTrimDialog(v) })
            row.addView(miniBtn("শেয়ার", cChipBg(), cChipTxt()) {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_STREAM, v.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(i, "ভিডিও শেয়ার করুন"))
            })
            row.addView(miniBtn("মুছুন", cRedSoft(), cRedTxt()) {
                AlertDialog.Builder(this)
                    .setTitle("ভিডিও মুছবেন?")
                    .setMessage(v.name)
                    .setPositiveButton("মুছুন") { _, _ ->
                        try {
                            contentResolver.delete(v.uri, null, null)
                            renderVideos()
                        } catch (_: Exception) {
                            Toast.makeText(this, "মুছা যায়নি", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("না", null)
                    .show()
            })

            card.addView(row)
            videoListContainer.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun showTrimDialog(v: VideoItem) {
        val totalSec = (v.durationMs / 1000L).toInt().coerceAtLeast(1)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
        }
        box.addView(makeText("মোট দৈর্ঘ্য: $totalSec সেকেন্ড", 12.5f, "#94A3B8"))
        val etStart = EditText(this).apply {
            hint = "শুরু (সেকেন্ড, যেমন 0)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("0")
        }
        val etEnd = EditText(this).apply {
            hint = "শেষ (সেকেন্ড, সর্বোচ্চ $totalSec)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(totalSec.toString())
        }
        box.addView(etStart)
        box.addView(etEnd)

        AlertDialog.Builder(this)
            .setTitle("ভিডিও ট্রিম করুন")
            .setView(box)
            .setPositiveButton("সেভ") { _, _ ->
                val s = etStart.text.toString().toIntOrNull() ?: 0
                val e = etEnd.text.toString().toIntOrNull() ?: totalSec
                if (s < 0 || e <= s || e > totalSec + 1) {
                    Toast.makeText(this, "সঠিক সেকেন্ড দিন", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "ট্রিম হচ্ছে...", Toast.LENGTH_SHORT).show()
                Thread {
                    val ok = RecStore.trimVideo(this, v.uri, s, e)
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (ok) "ট্রিম করা ভিডিও সেভ হয়েছে" else "ট্রিম ব্যর্থ হয়েছে",
                            Toast.LENGTH_SHORT
                        ).show()
                        renderVideos()
                    }
                }.start()
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor(cPage())) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(26), dp(16), dp(26))
        }

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(makeText("🔴 LightRec", 22f, cText(), bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        val btnTheme = miniBtn(if (isLightTheme) "🌙" else "☀️", cCard(), cText()) { toggleTheme() }
        headRow.addView(btnTheme)
        root.addView(headRow)
        root.addView(makeText("হালকা স্ক্রিন রেকর্ডার • কোনো বাবল বা কাউন্টডাউন ছাড়াই", 12f, cSubText()).apply {
            setPadding(0, dp(3), 0, dp(14))
        })

        // Big Start Button
        btnStartRec = Button(this).apply {
            text = "● ভিডিও শুরু করুন"
            textSize = 16.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = roundBg("#DC2626", 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setOnClickListener { startRecordFlow() }
        }
        root.addView(btnStartRec, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // Settings Card
        val setCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(cCard(), 18, cStroke())
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        setCard.addView(makeText("🎙 অডিও সোর্স", 13.5f, cText(), bold = true))
        val aRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val aRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val bMic = optBtn("মাইক্রোফোন") { RecStore.setAudioMode(this, RecStore.AUDIO_MIC); refreshControls() }
        val bInt = optBtn("ইন্টারনাল সাউন্ড") { RecStore.setAudioMode(this, RecStore.AUDIO_INTERNAL); refreshControls() }
        val bBoth = optBtn("মাইক + ইন্টারনাল") { RecStore.setAudioMode(this, RecStore.AUDIO_BOTH); refreshControls() }
        val bMute = optBtn("মিউট (শব্দহীন)") { RecStore.setAudioMode(this, RecStore.AUDIO_MUTE); refreshControls() }
        audioButtons = listOf(bMic, bInt, bBoth, bMute)
        aRow1.addView(bMic, weightLp(1f, 6)); aRow1.addView(bInt, weightLp(1f))
        aRow2.addView(bBoth, weightLp(1f, 6)); aRow2.addView(bMute, weightLp(1f))
        setCard.addView(aRow1, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        setCard.addView(aRow2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(12) })

        setCard.addView(makeText("🎬 ভিডিও কোয়ালিটি", 13.5f, cText(), bold = true))
        val qRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val q360 = optBtn("360p") { RecStore.setQuality(this, RecStore.QUAL_360); refreshControls() }
        val q720 = optBtn("720p") { RecStore.setQuality(this, RecStore.QUAL_720); refreshControls() }
        val q1080 = optBtn("1080p") { RecStore.setQuality(this, RecStore.QUAL_1080); refreshControls() }
        qualButtons = listOf(q360, q720, q1080)
        qRow.addView(q360, weightLp(1f, 6)); qRow.addView(q720, weightLp(1f, 6)); qRow.addView(q1080, weightLp(1f))
        setCard.addView(qRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(12) })

        setCard.addView(makeText("⚡ ফ্রেম রেট (FPS)", 13.5f, cText(), bold = true))
        val fRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val f30 = optBtn("30 FPS") { RecStore.setFps(this, 30); refreshControls() }
        val f60 = optBtn("60 FPS") { RecStore.setFps(this, 60); refreshControls() }
        fpsButtons = listOf(f30, f60)
        fRow.addView(f30, weightLp(1f, 6)); fRow.addView(f60, weightLp(1f))
        setCard.addView(fRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(12) })

        btnShakeToggle = optBtn("ফোন ঝাঁকালে ভিডিও থামবে: বন্ধ") {
            RecStore.setShakeStop(this, !RecStore.isShakeStop(this))
            refreshControls()
        }
        btnScreenOffToggle = optBtn("স্ক্রিন অফ করলে অটো থামবে: চালু") {
            RecStore.setScreenOffStop(this, !RecStore.isScreenOffStop(this))
            refreshControls()
        }
        setCard.addView(btnShakeToggle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        setCard.addView(btnScreenOffToggle, LinearLayout.LayoutParams(-1, -2))
        root.addView(setCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // Video List Card
        val listCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(cCard(), 18, cStroke())
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val listHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listHead.addView(makeText("📁 রেকর্ড করা ভিডিও", 14.5f, cText(), bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        listHead.addView(miniBtn("রিফ্রেশ", cChipBg(), cSubText()) { renderVideos() })
        listCard.addView(listHead)
        videoListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listCard.addView(videoListContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        root.addView(listCard)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun optBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 12.5f
        isAllCaps = false
        setTextColor(Color.WHITE)
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setPadding(dp(8), dp(10), dp(8), dp(10))
        setOnClickListener { onClick() }
    }

    private fun miniBtn(label: String, bgHex: String, textHex: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 11.5f
        isAllCaps = false
        setTextColor(Color.parseColor(textHex))
        background = roundBg(bgHex, 8)
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setPadding(dp(10), dp(6), dp(10), dp(6))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun weightLp(w: Float, right: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply { rightMargin = dp(right) }

    private fun makeText(txt: String, size: Float, colorHex: String, bold: Boolean = false): TextView = TextView(this).apply {
        text = txt
        textSize = size
        setTextColor(Color.parseColor(colorHex))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun roundBg(colorHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(colorHex))
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
