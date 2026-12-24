package com.johun.scratchwheel

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var title: TextView
    private lateinit var time: TextView
    private lateinit var hint: TextView
    private lateinit var power: Button

    private val refresh = object : Runnable {
        override fun run() {
            show()
            title.postDelayed(this, 50)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        fun text(size: Float, color: Int) = TextView(this).apply {
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
        }
        title = text(18f, Color.rgb(38, 38, 38)).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        time = text(28f, Color.rgb(38, 38, 38)).apply { typeface = Typeface.MONOSPACE }
        hint = text(14f, Color.rgb(105, 105, 100))
        power = Button(this).apply {
            setOnClickListener {
                if (ScratchService.instance != null) stopService(Intent(context, ScratchService::class.java)) else start()
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(236, 236, 232))
            addView(title)
            addView(time)
            addView(WheelView(context), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(hint)
            addView(power)
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left + pad, b.top + pad, b.right + pad, b.bottom + pad)
                insets
            }
        }
        setContentView(root)
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(light, light)
    }

    override fun onStart() {
        super.onStart()
        refresh.run()
    }

    override fun onStop() {
        title.removeCallbacks(refresh)
        super.onStop()
    }

    private fun show() {
        val s = ScratchService.instance
        fun TextView.set(t: String) {
            if (text.toString() != t) text = t
        }
        title.set(s?.let { listOfNotNull(it.title, it.artist).filter(String::isNotBlank).joinToString(" · ") }.orEmpty())
        time.set(if (s == null) "--:--" else clock(s.positionMs) + if (s.durationMs > 0) " / " + clock(s.durationMs) else "")
        hint.set(
            if (s == null) "휠을 켜면 화면 공유 허용을 묻습니다 (소리만 사용)"
            else s.problem ?: "판을 돌려 긁기 · 가운데를 눌러 재생/일시정지"
        )
        power.set(if (s == null) "휠 켜기" else "휠 끄기")
    }

    private fun clock(ms: Long) = "%d:%02d.%d".format(ms / 60000, ms / 1000 % 60, ms / 100 % 10)

    // ---- 권한: 알림 접근(재생 조종) → 녹음(소리 가져오기) → 화면 공유 ----

    private fun start() {
        val access = ComponentName(this, MediaAccess::class.java)
        if (!getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(access)) {
            Toast.makeText(this, "재생 중인 앱을 조종하려면 '스크래치 휠'의 알림 접근을 허용해 주세요", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, access.flattenToString())
            )
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        // 소리는 화면 전체 공유에서만 다른 앱 것까지 잡히므로 '앱 하나' 선택지를 건너뛴다
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()), 2)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
        else Toast.makeText(this, "소리를 가져오려면 마이크(녹음) 권한이 필요합니다", Toast.LENGTH_LONG).show()
    }

    @Deprecated("androidx 없이 쓰려고 옛 방식을 쓴다")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (code != 2 || result != RESULT_OK || data == null) return
        startForegroundService(
            Intent(this, ScratchService::class.java)
                .putExtra(ScratchService.EXTRA_CODE, result)
                .putExtra(ScratchService.EXTRA_DATA, data)
        )
    }
}
