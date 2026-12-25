package com.johun.scratchwheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class TapeTest {
    private val rate = 48000
    private val block = 192

    /** 값이 프레임 번호/10 인 소리. 읽은 값으로 헤드가 어디를 지나는지 안다. */
    private fun ramp(from: Int, frames: Int) = ShortArray(frames * 2) { ((from + it / 2) / 10).toShort() }

    /** [speed] 배로 [sec] 초 동안 손을 움직인 소리(왼쪽). 터치는 [hz] 로 온다. */
    private fun Tape.scratch(at: Double, speed: Double, sec: Double, hz: Double = 120.0, playing: Boolean = false): IntArray {
        grab(0.0, at, playing)
        val out = ArrayList<Int>()
        val buf = ShortArray(block * 2)
        var touch = 1 / hz
        for (b in 0 until (sec * rate / block).toInt()) {
            val now = b * block / rate.toDouble()
            while (touch + 0.002 <= now) { // 터치는 2ms 늦게 도착한다
                move(touch, at + speed * touch * rate)
                touch += 1 / hz
            }
            render(now, buf, block, 1.0, 1.0)
            for (i in 0 until block) out += buf[i * 2].toInt()
        }
        return out.toIntArray()
    }

    private fun rising(v: List<Int>) = v.zipWithNext().count { (a, b) -> b >= a } / (v.size - 1.0)

    @Test
    fun `뒤로 끌면 거꾸로 나고 손을 멈추면 조용하다`() {
        val t = Tape(rate, 4)
        t.append(ramp(0, rate), rate)
        val out = t.scratch(rate.toDouble(), -1.0, 0.5)
        assertTrue(rising(out.slice(4800 until 20000)) < 1.0 && out[20000] < out[4800] - 1000)
        assertTrue(t.realPercent >= 95) // 잡은 직후 16ms 는 담긴 끝에 멈춰 있다(무음)
        val buf = ShortArray(rate)
        t.render(0.5, buf, rate / 2, 1.0, 1.0) // 새 터치 없이 0.5초
        assertEquals(0, buf.last().toInt())
    }

    @Test
    fun `아직 못 들은 앞쪽으로 밀어도 음악이 앞으로 흐른다`() {
        val t = Tape(rate, 8)
        t.append(ramp(0, 3 * rate), 3 * rate)
        val out = t.scratch(3.0 * rate, 1.0, 1.0)
        assertTrue("역재생되면 안 된다", rising(out.slice(4800 until 40000)) > 0.99)
        assertEquals(0, t.realPercent)
    }

    @Test
    fun `앞으로 건너뛰어도 전에 들은 소리가 남는다`() {
        val t = Tape(rate, 30)
        t.append(ramp(0, 3 * rate), 3 * rate)
        t.cue(10L * rate) // 앞으로 긁고 놓은 자리
        t.append(ramp(0, 4800), 4800) // 0.1초만 듣고 다시 잡는다
        assertTrue(t.covers(0.0, 3.0 * rate))
        assertFalse(t.covers(2.0 * rate, 10.0 * rate))
        // 0.1초짜리 조각만 반복하지 않고 3초짜리에서 소리를 가져온다
        val out = t.scratch(10.1 * rate, 1.0, 1.0)
        assertTrue(out.slice(9600 until 40000).let { it.max() - it.min() } > 2000)
    }

    @Test
    fun `되감은 자리에 이어 담으면 한 구간이 되고 오래된 것부터 버린다`() {
        val t = Tape(rate, 4)
        t.append(ramp(0, 3 * rate), 3 * rate)
        t.cue(1L * rate)
        t.append(ramp(rate, rate), rate)
        assertTrue(t.covers(0.0, 3.0 * rate))
        t.cue(3L * rate)
        repeat(3) { t.append(ramp(0, rate), rate) }
        assertTrue(t.covers(2.0 * rate, 6.0 * rate))
        assertFalse(t.covers(1.0 * rate, 3.0 * rate))
    }

    @Test
    fun `손이 일정하게 돌면 음높이가 떨리지 않는다`() {
        for (hz in listOf(60.0, 120.0, 240.0)) {
            val t = Tape(rate, 4)
            t.append(ramp(0, 3 * rate), 3 * rate)
            val out = t.scratch(0.0, 1.0, 2.0, hz)
            // 값이 위치/10 이므로 5ms(240프레임) 동안 오른 양이 곧 속도다
            val speeds = (rate until rate + 40000 step 240).map { (out[it + 240] - out[it]) / 24.0 }
            assertTrue("$hz Hz: ${speeds.min()}~${speeds.max()}", speeds.max() - speeds.min() < 0.1)
        }
    }

    @Test
    fun `빨리 돌려도 고음이 잡음으로 접히지 않는다`() {
        val t = Tape(rate, 4)
        // 15kHz 를 3배로 돌리면 45kHz. 들리면 안 되는 소리다
        t.append(ShortArray(3 * rate * 2) { (10000 * sin(2 * PI * 15000 * (it / 2) / rate)).toInt().toShort() }, 3 * rate)
        val out = t.scratch(0.0, 3.0, 0.6)
        assertTrue("${out.drop(4800).max()}", out.slice(4800 until 24000).maxOf { abs(it) } < 2500)
    }

    @Test
    fun `손이 아무리 빨라도 3배속을 넘지 않고 손을 멈추면 따라 멈춘다`() {
        val t = Tape(rate, 8)
        t.append(ramp(0, 6 * rate), 6 * rate)
        t.scratch(6.0 * rate, -20.0, 0.5)
        assertTrue("${t.topSpeed}", t.topSpeed <= Tape.MAX_SPEED + 1e-6)
        assertEquals(4.5 * rate, t.head, 0.1 * rate) // 0.5초 동안 3배속
        val stopped = t.head
        t.render(0.5, ShortArray(rate), rate / 2, 1.0, 1.0)
        assertEquals(stopped, t.head, 0.1 * rate) // 미끄러진 9초를 뒤쫓지 않는다
    }

    @Test
    fun `놓으면 정속으로 이어 돌고 끝에서 0으로 줄어든다`() {
        val t = Tape(rate, 4)
        t.append(ramp(0, 3 * rate), 3 * rate)
        t.scratch(2.0 * rate, -1.0, 0.5)
        val at = t.coast()
        val buf = ShortArray(rate * 2)
        t.render(0.5, buf, rate, 1.0, 0.0)
        assertEquals(at + rate, t.head, 400.0)
        assertTrue(buf[2000] > 0)
        assertEquals(0, buf.last().toInt())
    }

    @Test
    fun `빈 테이프는 무음이다`() {
        assertTrue(Tape(rate, 1).scratch(9000.0, -2.0, 0.2, playing = true).all { it == 0 })
    }
}
