package com.johun.scratchwheel

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp

/**
 * 들은 소리를 곡의 위치대로 담아 두는 테이프(스테레오 16비트) + 손가락 속도대로 읽는 헤드.
 * 위치는 모두 "곡 처음부터 센 프레임 번호", 시각은 초 단위다. 안드로이드에 기대지 않아 PC에서 시험할 수 있다.
 */
class Tape(private val rate: Int, seconds: Int) {
    companion object {
        const val FOLLOW_SEC = 0.010 // 헤드가 손가락을 따라잡는 시간. 줄이면 날카롭고 늘리면 묵직하다
        const val INERTIA_SEC = 0.003 // 속도가 바뀌는 데 걸리는 시간
        const val MAX_SPEED = 3.0 // 이보다 빠르면 음악이 아니라 끼익 소리로 들린다
        private const val LOOP_SEC = 2.0
        private const val MIN_LOOP_SEC = 0.5 // 이보다 짧은 조각을 반복하면 음악이 아니라 윙 소리가 된다
        private const val BLEND_SEC = 0.01
    }

    /** 소리가 담긴 구간 [s, e) */
    private class Seg(var s: Long, var e: Long)

    private val cap = seconds.toLong() * rate
    private val buf = ShortArray((cap * 2).toInt())
    private val segs = ArrayList<Seg>() // 위치순, 서로 떨어져 있음

    /** 다음 소리가 적힐 곳 = 원본 앱이 지금 재생 중인 곳 */
    var write = 0L
        private set

    // ---- 담기 ----

    /** 원본이 [at] 위치부터 소리를 내기 시작한다 */
    @Synchronized
    fun cue(at: Long) {
        write = at.coerceAtLeast(0)
    }

    @Synchronized
    fun append(src: ShortArray, frames: Int) {
        val from = write
        val to = from + frames
        // 담긴 구간이 모두 cap 길이 안에 있어야 고리 버퍼에서 서로 덮어쓰지 않는다
        if (segs.isNotEmpty() && from < segs.last().e - cap) segs.clear()
        val oldest = maxOf(to, segs.lastOrNull()?.e ?: 0) - cap
        segs.removeAll { it.e <= oldest }
        segs.firstOrNull()?.let { it.s = maxOf(it.s, oldest) }

        for (i in 0 until frames) {
            val at = ((from + i) % cap).toInt() * 2
            buf[at] = src[i * 2]
            buf[at + 1] = src[i * 2 + 1]
        }
        write = to
        val new = Seg(from, to)
        segs.removeAll { old ->
            (old.s <= new.e && old.e >= new.s).also {
                if (it) {
                    new.s = minOf(new.s, old.s)
                    new.e = maxOf(new.e, old.e)
                }
            }
        }
        val at = segs.indexOfFirst { it.s > new.s }
        segs.add(if (at < 0) segs.size else at, new)
    }

    /** 다른 곡으로 바뀌었을 때 */
    @Synchronized
    fun clear() = segs.clear()

    @Synchronized
    fun covers(from: Double, to: Double) = segs.any { it.s <= from && to <= it.e }

    // ---- 긁기 ----

    @Volatile
    var head = 0.0
        private set
    private var speed = 0.0
    private var coasting = false
    private var slip = 0.0 // 손이 최고 속도보다 빨라 판 위에서 미끄러진 거리

    // 최근 손가락 궤적 (시각, 위치). 소리는 조금 지난 시각의 궤적을 따라가므로 터치 간격의 계단이 들리지 않는다
    private val times = DoubleArray(16)
    private val spots = DoubleArray(16)
    private var points = 0
    private var gap = 0.0 // 터치 간격(초)
    private var clock = 0.0

    /** 이번에 긁으며 실제 소리를 읽은 비율(%)과 최고 속도(배) */
    val realPercent get() = if (total == 0L) 0 else (real * 100 / total).toInt()
    var topSpeed = 0.0
        private set
    private var total = 0L
    private var real = 0L

    /** 헤드를 [at] 에 놓고 손으로 잡는다. [playing] 이면 돌던 판을 멈추는 소리가 난다. */
    @Synchronized
    fun grab(now: Double, at: Double, playing: Boolean) {
        head = at
        speed = if (playing) 1.0 else 0.0
        coasting = false
        slip = 0.0
        times[0] = now
        spots[0] = at
        points = 1
        gap = 1 / 120.0
        clock = now - delay()
        total = 0
        real = 0
        topSpeed = 0.0
    }

    @Synchronized
    fun move(time: Double, to: Double) {
        val dt = time - times[points - 1]
        if (dt <= 0) return
        if (dt > 0.03) point(time - gap, spots[points - 1]) // 가만히 있던 동안에는 신호가 오지 않는다
        else gap += (dt.coerceIn(0.004, 0.02) - gap) * 0.2
        point(time, to)
    }

    /** 다음 터치가 도착하기 전에 궤적이 바닥나지 않도록 뒤처져 읽는 시간 */
    private fun delay() = gap * 1.3 + 0.005

    private fun point(time: Double, spot: Double) {
        if (points == times.size) {
            times.copyInto(times, 0, 1)
            spots.copyInto(spots, 0, 1)
            points--
        }
        times[points] = time
        spots[points] = spot
        points++
    }

    /** 손을 놓아 판이 정속으로 돌게 한다. 놓은 위치를 돌려준다. */
    @Synchronized
    fun coast(): Double {
        coasting = true
        return head
    }

    /** 소리 한 조각을 만든다. 크기는 [g0] 에서 [g1] 로 이어진다. */
    @Synchronized
    fun render(now: Double, out: ShortArray, frames: Int, g0: Double, g1: Double) {
        val late = now - delay() - clock
        clock += if (abs(late) > 0.02) late else late * 0.02
        val follow = 1 / (FOLLOW_SEC * rate)
        val inertia = 1 - exp(-1 / (INERTIA_SEC * rate))
        for (i in 0 until frames) {
            var want = 1.0
            if (!coasting) {
                val ahead = finger(clock + i.toDouble() / rate) - slip - head
                want = (ahead * follow).coerceIn(-MAX_SPEED, MAX_SPEED)
                slip += ahead - want / follow // 손이 멈추면 밀린 거리를 뒤쫓지 않고 판도 바로 멈춘다
            }
            speed += (want - speed) * inertia
            head += speed
            val v = abs(speed)
            topSpeed = maxOf(topSpeed, v)
            // 빨리 돌리면 지나간 구간을 평균 내야 고음이 디지털 잡음으로 접히지 않는다
            val taps = ceil(v).toInt().coerceIn(1, 12)
            left = 0.0
            right = 0.0
            var heard = false
            for (t in 0 until taps) heard = read(head - speed * t / taps)
            total++
            if (heard) real++
            // 멈춘 판은 소리가 없다
            val gain = minOf(1.0, v * 4) * (g0 + (g1 - g0) * (i + 1) / frames) / taps
            out[i * 2] = (left * gain).toInt().toShort()
            out[i * 2 + 1] = (right * gain).toInt().toShort()
        }
        clock += frames.toDouble() / rate
    }

    private fun finger(t: Double): Double {
        var j = points - 1
        if (t >= times[j]) return spots[j]
        while (j > 0 && times[j - 1] > t) j--
        if (j == 0) return spots[0]
        return spots[j - 1] + (spots[j] - spots[j - 1]) * (t - times[j - 1]) / (times[j] - times[j - 1])
    }

    // ---- 읽기 ----

    private var left = 0.0
    private var right = 0.0

    /** [pos] 의 소리를 [left]/[right] 에 더한다. 실제로 들었던 소리면 true */
    // ponytail: 아직 재생 안 한 구간의 소리는 구할 길이 없어, 바로 앞에서 들은 2초를 같은 방향으로 이어 붙인다.
    // 진짜 소리를 내려면 원본 파일을 직접 여는 자체 재생기가 필요하다.
    private fun read(pos: Double): Boolean {
        val blend = BLEND_SEC * rate
        // 초당 수만 번 불리므로 객체를 만들지 않게 직접 훑는다
        var here: Seg? = null
        var loop: Seg? = null // 되도록 바로 앞, 없으면 가장 앞의 넉넉한 구간
        for (i in segs.indices) {
            val g = segs[i]
            if (g.s <= pos && pos < g.e - 1) here = g
            if (g.e - g.s >= MIN_LOOP_SEC * rate && (loop == null || g.s <= pos)) loop = g
        }
        if (here != null && (here !== loop || pos < here.e - blend)) {
            add(pos, 1.0, here)
            return true
        }
        if (loop == null) return false
        val span = minOf(LOOP_SEC * rate, loop.e - loop.s - blend)
        val o = (pos - loop.e).mod(span)
        val p = loop.e - span + o
        // 이음매: 끝 10ms 동안 반복 시작점 바로 앞의 소리로 넘어간다
        val w = ((o - (span - blend)) / blend).coerceAtLeast(0.0)
        add(p, 1 - w, loop)
        if (w > 0) add(p - span, w, loop)
        return here != null
    }

    private fun add(pos: Double, weight: Double, seg: Seg) {
        val i = pos.toLong().coerceIn(seg.s, maxOf(seg.s, seg.e - 2))
        val a = (i % cap).toInt() * 2
        val b = ((i + 1) % cap).toInt() * 2
        val f = (pos - i).coerceIn(0.0, 1.0)
        left += (buf[a] + (buf[b] - buf[a]) * f) * weight
        right += (buf[a + 1] + (buf[b + 1] - buf[a + 1]) * f) * weight
    }
}
