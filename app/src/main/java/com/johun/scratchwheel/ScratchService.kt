package com.johun.scratchwheel

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread
import kotlin.math.abs

/** 알림 접근 권한을 받기 위한 빈 껍데기. 이 권한이 있어야 다른 앱의 재생을 조종할 수 있다. */
class MediaAccess : NotificationListenerService()

/**
 * 다른 앱 소리를 [Tape] 에 계속 담다가, 휠을 잡으면 원본을 멈추고 테이프를 손가락대로 재생한다.
 * 놓으면 원본을 그 위치로 옮겨 다시 재생한다. 잡기/끌기/놓기는 모두 메인 스레드에서 부른다.
 */
class ScratchService : Service() {
    companion object {
        const val TAG = "ScratchWheel"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val RATE = 48000
        const val TAPE_SEC = 120
        const val SEC_PER_TURN = 1.8 // LP판(33⅓rpm) 한 바퀴
        private const val BLOCK = 192 // 4ms

        var instance: ScratchService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val tape = Tape(RATE, TAPE_SEC)
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null

    @Volatile
    private var alive = false

    // ---- 재생 중인 앱 ----

    private val sessions by lazy { getSystemService(MediaSessionManager::class.java) }
    private var media: MediaController? = null
    private var state: PlaybackState? = null
    private var trackKey: String? = null
    private var settleUntil = 0L // 우리가 옮긴 직후에 오는 상태 변화는 무시한다

    @Volatile
    private var sourcePlaying = false

    @Volatile
    private var lastSoundAt = 0L

    val title get() = media?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
    val artist get() = media?.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
    val spinning get() = sourcePlaying && !grabbed

    /** 화면에 띄울 안내. 문제가 없으면 null */
    val problem: String?
        get() {
            val m = media ?: return "재생 중인 미디어가 없습니다"
            val s = m.playbackState ?: return "재생 중인 미디어가 없습니다"
            if (sourcePlaying && SystemClock.elapsedRealtime() - lastSoundAt > 5000) {
                return "소리를 가져올 수 없습니다. 이 앱이 막아 둔 경우 위치 이동만 됩니다"
            }
            if (s.actions and PlaybackState.ACTION_SEEK_TO == 0L) return "이 앱은 위치 이동을 지원하지 않습니다"
            return null
        }

    private val onSessions = MediaSessionManager.OnActiveSessionsChangedListener { pick(it.orEmpty()) }

    private val onMedia = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(s: PlaybackState?) = update(s)
        override fun onMetadataChanged(m: MediaMetadata?) = checkTrack()
        override fun onSessionDestroyed() = repick()
    }

    private fun repick() = pick(sessions.getActiveSessions(ComponentName(this, MediaAccess::class.java)))

    private fun pick(all: List<MediaController>) {
        if (grabbed) return // 긁는 동안에는 상대를 바꾸지 않는다. 놓을 때 다시 고른다
        val next = all.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: all.firstOrNull { it.sessionToken == media?.sessionToken } // 잠깐 멈췄다고 다른 앱으로 넘어가지 않는다
            ?: all.firstOrNull()
        if (next?.sessionToken == media?.sessionToken) return
        media?.unregisterCallback(onMedia)
        media = next
        next?.registerCallback(onMedia, main)
        state = null
        tape.clear()
        checkTrack()
        update(next?.playbackState)
    }

    private fun checkTrack() {
        val key = "$title/$artist"
        if (key != trackKey) tape.clear()
        trackKey = key
    }

    private fun update(s: PlaybackState?) {
        val now = SystemClock.elapsedRealtime()
        val old = state
        // 원본 앱에서 직접 위치를 옮겼으면 담아 둔 소리와 이어지지 않는다
        if (!grabbed && now > settleUntil && old != null && s != null && abs(position(s, now) - position(old, now)) > 1500) {
            tape.clear()
        }
        state = s
        val playing = s?.state == PlaybackState.STATE_PLAYING
        if (playing && !sourcePlaying) lastSoundAt = now
        sourcePlaying = playing
    }

    private fun position(s: PlaybackState, now: Long): Double {
        val moved = if (s.state == PlaybackState.STATE_PLAYING) (now - s.lastPositionUpdateTime) * s.playbackSpeed.toDouble() else 0.0
        return s.position + moved
    }

    val durationMs get() = media?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
    val positionMs: Long
        get() = if (grabbed) headMs() else state?.let { position(it, SystemClock.elapsedRealtime()).toLong() } ?: 0L

    fun togglePlay() {
        val c = media?.transportControls ?: return
        if (sourcePlaying) c.pause() else c.play()
    }

    // ---- 휠 ----

    @Volatile
    private var grabbed = false

    @Volatile
    private var target = 0.0
    private val wake = Semaphore(0)
    private var resume = false
    private var grabFrame = 0.0
    private var grabMs = 0.0
    private var grabSpeed = 1.0

    private fun headMs() = (grabMs + (tape.head - grabFrame) / RATE * 1000 * grabSpeed).toLong()

    fun grab() {
        if (grabbed) return
        val s = state ?: return
        resume = sourcePlaying
        grabMs = position(s, SystemClock.elapsedRealtime())
        grabSpeed = s.playbackSpeed.toDouble().takeIf { it > 0 } ?: 1.0
        tape.grab(resume)
        grabFrame = tape.head
        target = grabFrame
        grabbed = true
        wake.release()
        if (resume) media?.transportControls?.pause()
        Log.d(TAG, "grab ${grabMs.toLong()}ms playing=$resume")
    }

    /** [turns] 는 잡은 뒤로 돌린 바퀴 수 (시계 방향이 +) */
    fun drag(turns: Double) {
        if (!grabbed) return
        val perMs = RATE / 1000.0 / grabSpeed
        val first = grabFrame - grabMs * perMs
        val end = if (durationMs > 0) grabFrame + (durationMs - grabMs) * perMs else Double.MAX_VALUE
        target = (grabFrame + turns * SEC_PER_TURN * RATE).coerceIn(first, maxOf(first, end))
    }

    fun release() {
        if (!grabbed) return
        val to = headMs().coerceAtLeast(0)
        val now = SystemClock.elapsedRealtime()
        tape.release()
        settleUntil = now + 2000
        grabbed = false
        media?.transportControls?.run {
            seekTo(to)
            if (resume) play()
        }
        Log.d(TAG, "release ${to}ms (${to - grabMs.toLong()}ms 이동)")
        repick()
    }

    // ---- 소리 ----

    private fun startCapture(mp: MediaProjection) {
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(applicationInfo.uid) // 우리가 내는 긁는 소리는 담지 않는다
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val rec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(RATE) // 0.25초
            .setAudioPlaybackCaptureConfig(config)
            .build()
        record = rec
        rec.startRecording()
        thread(name = "capture") {
            val buf = ShortArray(960) // 10ms
            var waiting = true // 다시 재생한 뒤 첫 소리가 날 때까지의 무음은 담지 않아야 테이프가 이어진다
            while (alive) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                val sound = (0 until n).any { buf[it].toInt() != 0 }
                if (sound) lastSoundAt = SystemClock.elapsedRealtime()
                if (grabbed || !sourcePlaying) {
                    waiting = true
                    continue
                }
                if (waiting && !sound) continue
                waiting = false
                tape.append(buf, n / 2)
            }
        }
    }

    private fun startPlayer() {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val track = AudioTrack.Builder()
            .setAudioFormat(format)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            )
            .build()
        thread(name = "scratch", priority = Thread.MAX_PRIORITY) {
            val out = ShortArray(BLOCK * 2)
            while (alive) {
                wake.acquire()
                if (!alive) break
                track.play()
                var peak = 0
                while (alive && grabbed) {
                    tape.render(target, out, BLOCK, false)
                    peak = maxOf(peak, out.maxOf { abs(it.toInt()) })
                    if (track.write(out, 0, out.size) < 0) break
                }
                // 놓은 순간 헤드 위치는 이미 정해졌으므로 여기서 더 움직여도 상관없다
                tape.render(target, out, BLOCK, true)
                track.write(out, 0, out.size)
                track.stop()
                Log.d(TAG, "긁은 소리 최대 크기 $peak, 끊김 ${track.underrunCount}")
            }
            track.release()
        }
    }

    // ---- 서비스 ----

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (alive) return START_NOT_STICKY
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val mp = intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)?.let {
            getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED), it)
        }
        if (mp == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 사용자가 상태 표시줄에서 공유를 끝내거나 화면을 잠그면 같이 끝난다
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopSelf()
        }, main)
        projection = mp
        alive = true
        try {
            startCapture(mp)
            startPlayer()
            sessions.addOnActiveSessionsChangedListener(onSessions, ComponentName(this, MediaAccess::class.java), main)
            repick()
        } catch (e: Exception) {
            Log.e(TAG, "start", e)
            stopSelf()
            return START_NOT_STICKY
        }
        instance = this
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("wheel", "스크래치 휠", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "wheel")
            .setSmallIcon(R.drawable.ic_wheel)
            .setContentTitle("스크래치 휠 켜짐")
            .setContentText("눌러서 휠 열기")
            .setContentIntent(open)
            .build()
    }

    override fun onDestroy() {
        if (grabbed) release()
        instance = null
        alive = false
        wake.release()
        sessions.removeOnActiveSessionsChangedListener(onSessions)
        media?.unregisterCallback(onMedia)
        main.removeCallbacksAndMessages(null)
        runCatching { record?.stop() }
        record?.release()
        projection?.stop()
        super.onDestroy()
    }
}
