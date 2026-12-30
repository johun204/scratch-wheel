package com.johun.scratchwheel

import com.johun.scratchwheel.Detents.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class DetentsTest {
    private val hz = 120

    /** 초마다 [speed](시각) 도로 돌렸을 때 울린 (시각, 종류, 세기) */
    private fun run(sec: Double, speed: (Double) -> Double): List<Triple<Double, Kind, Float>> {
        val d = Detents()
        d.grab(0.0)
        return (1..(sec * hz).toInt()).mapNotNull {
            val t = it / hz.toDouble()
            val k = d.move(t, speed(t) / hz)
            if (k == Kind.NONE) null else Triple(t, k, d.strength)
        }
    }

    @Test
    fun `빨리 돌리면 더 촘촘하고 세다`() {
        val slow = run(2.0) { 60.0 }
        val fast = run(2.0) { 300.0 }
        assertTrue("${slow.size} ${fast.size}", slow.size in 8..10 && fast.size > slow.size * 3)
        assertTrue(fast.last().third > slow.last().third * 1.5)
        assertTrue((slow + fast).all { it.second == Kind.TICK })
    }

    @Test
    fun `아무리 빨라도 뭉개지지 않고 세기는 1을 넘지 않는다`() {
        val out = run(1.0) { 5000.0 }
        assertTrue(out.zipWithNext().all { (a, b) -> b.first - a.first >= Detents.MIN_SEC - 1e-9 })
        assertEquals(1f, out.last().third, 1e-3f)
    }

    @Test
    fun `앞뒤로 긁으면 꺾을 때마다 한 번 묵직하게 울린다`() {
        // 0.4초에 한 번 왕복: 2초 동안 방향이 10번 바뀐다(마지막은 끝나는 순간이라 빠질 수 있다)
        val turns = run(2.0) { 800 * sin(2 * Math.PI * it / 0.4) }.filter { it.second == Kind.TURN }
        assertTrue("${turns.size}", turns.size in 9..10)
        assertTrue(turns.all { it.third > 0.6f })
    }

    @Test
    fun `가만히 잡고 있으면 손떨림에 울리지 않는다`() {
        assertTrue(run(3.0) { 60 * sin(2 * Math.PI * 9 * it) }.isEmpty())
    }
}
