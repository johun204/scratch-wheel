package com.johun.scratchwheel

import kotlin.math.abs
import kotlin.math.exp

/**
 * 방금 들은 소리를 담아 두는 고리 버퍼(스테레오 16비트) + 손가락 속도대로 읽는 헤드.
 * 위치는 모두 "녹음 시작부터 센 프레임 번호"다. 안드로이드에 기대지 않아 PC에서 시험할 수 있다.
 */
class Tape(private val rate: Int, seconds: Int) {
    companion object {
        const val FOLLOW_SEC = 0.025 // 헤드가 손가락을 따라잡는 시간. 줄이면 날카롭고 늘리면 묵직하다
        const val INERTIA_SEC = 0.005 // 속도가 바뀌는 데 걸리는 시간. 터치 간격(8ms)의 계단 소리를 없앤다
    }

    private val cap = seconds * rate
    private val buf = ShortArray(cap * 2)
    private var start = 0L // 남아 있는 가장 오래된 프레임
    private var end = 0L // 담긴 마지막 프레임 + 1

    /** 다음 소리가 적힐 곳 = 원본 앱이 지금 재생 중인 곳 */
    var write = 0L
        private set

    var head = 0.0
        private set
    private var speed = 0.0

    @Synchronized
    fun append(src: ShortArray, frames: Int) {
        for (i in 0 until frames) {
            val at = (write % cap).toInt() * 2
            buf[at] = src[i * 2]
            buf[at + 1] = src[i * 2 + 1]
            write++
        }
        end = maxOf(end, write)
        start = maxOf(start, end - cap)
    }

    /** 곡이 바뀌는 등 담긴 소리가 더는 이어지지 않을 때 */
    @Synchronized
    fun clear() {
        start = write
        end = write
    }

    @Synchronized
    fun grab(playing: Boolean) {
        head = write.toDouble()
        speed = if (playing) 1.0 else 0.0 // 돌던 판을 손으로 멈추는 소리가 난다
    }

    /** 원본을 헤드 위치로 옮긴 뒤 부른다. 앞으로 들어올 소리가 여기에 이어진다. */
    @Synchronized
    fun release() {
        val at = head.toLong()
        val kept = at in start..end
        write = at.coerceAtLeast(0)
        if (!kept) clear()
    }

    /** 헤드를 [target] 으로 끌고 가며 지나간 소리를 [out] 에 쓴다. [last] 면 끝을 0으로 줄여 딱 소리를 막는다. */
    @Synchronized
    fun render(target: Double, out: ShortArray, frames: Int, last: Boolean) {
        val follow = 1 / (FOLLOW_SEC * rate)
        val inertia = 1 - exp(-1 / (INERTIA_SEC * rate))
        for (i in 0 until frames) {
            speed += ((target - head) * follow - speed) * inertia
            head += speed
            // 멈춘 판은 소리가 없다
            var gain = minOf(1.0, abs(speed) * 4)
            if (last) gain *= 1.0 - (i + 1.0) / frames
            val at = fold(head)
            out[i * 2] = (sample(at, 0) * gain).toInt().toShort()
            out[i * 2 + 1] = (sample(at, 1) * gain).toInt().toShort()
        }
    }

    // ponytail: 아직 재생 안 한 앞부분은 소리를 구할 길이 없어, 끝의 2초를 왕복해 긁는 소리를 낸다.
    // 진짜 소리를 내려면 원본 파일을 직접 여는 자체 재생기가 필요하다.
    private fun fold(pos: Double): Double {
        val lo = start.toDouble()
        val hi = end - 1.0
        if (pos in lo..hi || hi <= lo) return pos
        val span = minOf(2.0 * rate, hi - lo)
        val over = (if (pos > hi) pos - hi else lo - pos) % (2 * span)
        val back = if (over <= span) over else 2 * span - over
        return if (pos > hi) hi - back else lo + back
    }

    private fun sample(pos: Double, ch: Int): Double {
        if (end - start < 2) return 0.0
        val i = pos.toLong().coerceIn(start, end - 2)
        val a = buf[(i % cap).toInt() * 2 + ch]
        val b = buf[((i + 1) % cap).toInt() * 2 + ch]
        return a + (b - a) * (pos - i).coerceIn(0.0, 1.0)
    }
}
