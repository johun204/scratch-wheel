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
import android.os.Process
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
        private const val FADE = 0.1 // 원본에 넘겨줄 때 조각마다 줄이는 크기 (40ms에 걸쳐 사라진다)
        private const val HANDOFF_LIMIT_MS = 1500 // 원본이 이때까지 소리를 안 내면 기다리지 않는다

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

    @Volatile
    private var state: PlaybackState? = null
    private var trackKey: String? = null

    @Volatile
    private var settleUntil = 0L // 우리가 옮긴 직후에 오는 상태 변화는 무시한다

    @Volatile
    private var sourcePlaying = false

    @Volatile
    private var srcSpeed = 1.0 // 원본 앱의 배속

    @Volatile
    private var reanchor = false // 원본 앱에서 직접 위치를 옮겼다

    @Volatile
    private var lastSoundAt = 0L

    val title get() = media?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
    val artist get() = media?.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
    val spinning get() = !grabbed && (sourcePlaying || cueAt >= 0)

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
        newTape()
        checkTrack()
        update(next?.playbackState)
    }

    private fun newTape() {
        tape.clear()
        cueAt = -1
        reanchor = true
    }

    private fun checkTrack() {
        val key = "$title/$artist"
        if (key != trackKey) newTape()
        trackKey = key
    }

    private fun update(s: PlaybackState?) {
        val now = SystemClock.elapsedRealtime()
        val old = state
        if (!grabbed && now > settleUntil && old != null && s != null && abs(position(s, now) - position(old, now)) > 1500) {
            reanchor = true
        }
        val speed = s?.playbackSpeed?.toDouble() ?: 0.0
        if (speed > 0 && speed != srcSpeed) { // 배속이 다르면 담아 둔 소리와 속도가 맞지 않는다
            srcSpeed = speed
            newTape()
        }
        state = s
        val playing = s?.state == PlaybackState.STATE_PLAYING
        if (playing && !sourcePlaying) lastSoundAt = now
        sourcePlaying = playing
        if (grabbed && s?.state == PlaybackState.STATE_PAUSED) sourceAt = frames(s.position.toDouble())
    }

    private fun position(s: PlaybackState, now: Long): Double {
        val moved = if (s.state == PlaybackState.STATE_PLAYING) (now - s.lastPositionUpdateTime) * s.playbackSpeed.toDouble() else 0.0
        return s.position + moved
    }

    // 테이프 위치(프레임) ↔ 곡 위치(ms)
    private fun frames(ms: Double) = ms * RATE / 1000 / srcSpeed
    private fun ms(frames: Double) = (frames * 1000 / RATE * srcSpeed).toLong()

    val durationMs get() = media?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
    val positionMs: Long
        get() = if (grabbed || cueAt >= 0) ms(tape.head)
        else state?.let { position(it, SystemClock.elapsedRealtime()).toLong() } ?: 0L

    fun togglePlay() {
        val c = media?.transportControls ?: return
        if (sourcePlaying || cueAt >= 0) c.pause() else c.play()
        cueAt = -1
        settleUntil = 0
    }

    // ---- 휠 ----

    @Volatile
    private var grabbed = false
    private val wake = Semaphore(0)
    private var resume = false
    private var grabAt = 0.0
    private var sourceAt = 0.0 // 원본 앱이 멈춰 있는 위치

    // 놓은 뒤 원본이 다시 소리를 낼 때까지의 상태
    @Volatile
    private var cueAt = -1L // 원본의 첫 소리가 놓일 테이프 위치. 기다리는 중이 아니면 -1

    @Volatile
    private var releasedAt = 0L

    @Volatile
    private var silent = false // 잡은 뒤로 원본이 실제로 조용해진 적이 있는가

    @Volatile
    private var resumeMs = 250.0 // 원본이 다시 소리 내기까지 걸리는 시간. 놓을 때마다 배운다

    fun grab() {
        if (grabbed) return
        val s = state ?: return
        val now = SystemClock.elapsedRealtime()
        val waiting = cueAt >= 0
        resume = sourcePlaying || waiting || (now < settleUntil && resume)
        if (waiting) {
            grabAt = tape.head // 원본이 돌아오기 전에 다시 잡았다. 들리던 곳에서 이어 간다
        } else {
            val at = frames(position(s, now))
            grabAt = if (now < settleUntil || abs(tape.write - at) < RATE) tape.write.toDouble() else at
            sourceAt = grabAt
        }
        silent = !resume
        cueAt = -1
        tape.grab(seconds(), grabAt, resume)
        grabbed = true
        wake.release()
        if (resume) media?.transportControls?.pause()
    }

    /** [turns] 는 잡은 뒤로 돌린 바퀴 수(시계 방향이 +), [time] 은 손이 거기 있던 시각(초) */
    fun drag(time: Double, turns: Double) {
        if (!grabbed) return
        val end = if (durationMs > 0) frames(durationMs.toDouble()) else Double.MAX_VALUE
        tape.move(time, (grabAt + turns * SEC_PER_TURN * RATE).coerceIn(0.0, maxOf(0.0, end)))
    }

    fun release() {
        if (!grabbed) return
        val now = SystemClock.elapsedRealtime()
        val at = tape.coast()
        val lead = resumeMs * RATE / 1000
        val to = when {
            abs(at - grabAt) < RATE / 20 -> sourceAt // 돌리지 않고 잡기만 했다
            // 이어질 소리가 테이프에 있으면 그걸 들려주는 동안 원본은 그만큼 앞에서 기다리게 한다
            resume && tape.covers(at, at + lead + RATE / 4) -> at + lead
            else -> at
        }
        settleUntil = now + 2000
        releasedAt = now
        if (resume) cueAt = to.toLong() else tape.cue(to.toLong())
        grabbed = false
        media?.transportControls?.run {
            if (abs(to - sourceAt) > RATE / 20) seekTo(ms(to))
            if (resume) play()
        }
        sourceAt = to
        Log.i(TAG, "놓음: ${ms(at - grabAt)}ms 이동, 실제 소리 ${tape.realPercent}%%, 최고 %.1f배".format(tape.topSpeed))
        repick()
    }

    /** 놓은 뒤 원본이 아직 조용해서 테이프로 공백을 메워야 하는가 */
    private fun bridging() = cueAt >= 0 && silent && SystemClock.elapsedRealtime() - releasedAt < HANDOFF_LIMIT_MS

    // MotionEvent 시각과 같은 시계
    private fun seconds() = System.nanoTime() / 1e9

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
            var waiting = true // 첫 소리가 날 때까지의 무음은 담지 않고, 첫 소리의 위치를 테이프에 맞춘다
            while (alive) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                val now = SystemClock.elapsedRealtime()
                val sound = (0 until n).any { buf[it].toInt() != 0 }
                if (sound) lastSoundAt = now else silent = true
                if (grabbed) {
                    waiting = true
                    continue
                }
                if (reanchor) {
                    reanchor = false
                    waiting = true
                }
                if (waiting) {
                    val cue = cueAt
                    if (cue >= 0 && now - releasedAt < HANDOFF_LIMIT_MS) {
                        if (!sound || !silent) continue // 멈추기 전의 소리가 아직 새어 나오는 중
                        tape.cue(cue)
                        val took = now - releasedAt
                        resumeMs += (took - resumeMs) * 0.5
                        Log.i(TAG, "원본 소리 복귀 ${took}ms (예상값 ${resumeMs.toInt()}ms)")
                    } else {
                        val s = state
                        if (!sound || !sourcePlaying || s == null) {
                            if (cue >= 0) cueAt = -1
                            continue
                        }
                        tape.cue(frames(position(s, now)).toLong())
                    }
                    cueAt = -1
                    waiting = false
                } else if (!sourcePlaying && now > settleUntil) {
                    waiting = true
                    continue
                }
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
        thread(name = "scratch") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val out = ShortArray(BLOCK * 2)
            while (alive) {
                wake.acquire()
                if (!alive) break
                track.play()
                var gain = 1.0
                // 잡고 있는 동안, 그리고 놓은 뒤 원본이 소리를 되찾을 때까지 소리를 낸다
                while (alive && (grabbed || gain > 0)) {
                    val next = if (grabbed || bridging()) minOf(1.0, gain + 0.25) else maxOf(0.0, gain - FADE)
                    tape.render(seconds(), out, BLOCK, gain, next)
                    gain = next
                    if (track.write(out, 0, out.size) < 0) break
                }
                track.stop()
                Log.i(TAG, "소리 끊김 누적 ${track.underrunCount}")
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
