package com.johun.scratchwheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TapeTest {
    private val rate = 48000

    /** 값이 프레임 번호/10 인 소리. 읽은 값으로 헤드가 어디를 지나는지 안다. */
    private fun ramp(from: Int, frames: Int) = ShortArray(frames * 2) { ((from + it / 2) / 10).toShort() }

    private fun Tape.run(target: Double, sec: Double): ShortArray {
        val n = (sec * rate).toInt()
        return ShortArray(n * 2).also { render(target, it, n, false) }
    }

    @Test
    fun `뒤로 끌면 소리가 거꾸로 나오고 멈추면 조용하다`() {
        val t = Tape(rate, 4)
        t.append(ramp(0, rate), rate)
        t.grab(playing = false)
        val out = t.run(rate - 24000.0, 0.5)
        val mid = (1000 until 3000).map { out[it * 2] }
        assertTrue("값이 줄어들어야 한다", mid.zipWithNext().all { (a, b) -> b <= a } && mid.last() < mid.first())
        assertEquals(24000.0, t.head, 1.0)
        assertEquals(0, out.last().toInt())
    }

    @Test
    fun `놓으면 그 자리에 이어서 담긴다`() {
        val t = Tape(rate, 4)
        t.append(ramp(0, rate), rate)
        t.grab(playing = false)
        t.run(24000.0, 0.5)
        t.release()
        assertTrue(abs(t.write - 24000) <= 1)
        // 되감은 뒤 다시 앞으로 끌면 전에 담은 소리가 남아 있다
        t.grab(playing = false)
        val out = t.run(40000.0, 0.5)
        assertTrue(out.max() in 3800..4000)
    }

    @Test
    fun `담긴 범위를 벗어나도 소리가 나고 다시 담기 시작한다`() {
        val t = Tape(rate, 2)
        t.append(ramp(0, rate), rate)
        t.append(ramp(rate, rate), rate)
        t.append(ramp(2 * rate, rate), rate) // 고리가 한 바퀴 돈 상태
        t.grab(playing = true)
        val out = t.run(5.0 * rate, 0.1)
        assertTrue(out.any { it.toInt() != 0 })
        t.run(5.0 * rate, 0.5)
        t.release()
        assertTrue(abs(t.write - 5L * rate) <= 1)
        t.append(ramp(0, rate), rate)
        t.grab(playing = false)
        assertTrue(t.run(5.5 * rate, 0.2).any { it.toInt() != 0 })
    }

    @Test
    fun `빈 테이프는 무음이고 마지막 조각은 0으로 끝난다`() {
        val t = Tape(rate, 1)
        t.grab(playing = true)
        assertTrue(t.run(-9000.0, 0.1).all { it.toInt() == 0 })
        t.append(ShortArray(rate * 2) { 10000 }, rate)
        t.grab(playing = true)
        val out = ShortArray(480 * 2)
        t.render(0.0, out, 480, true)
        assertTrue(out[100].toInt() != 0)
        assertEquals(0, out.last().toInt())
    }
}
