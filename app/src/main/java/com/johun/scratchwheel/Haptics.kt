package com.johun.scratchwheel

import android.content.Context
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibrationEffect.Composition.PRIMITIVE_CLICK
import android.os.VibratorManager
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

/**
 * 판의 움직임에서 진동할 순간과 세기를 고른다. 각도는 도, 시각은 초.
 * 안드로이드에 기대지 않아 PC에서 시험할 수 있다.
 */
class Detents {
    companion object {
        const val GAP = 20.0 // 이만큼 돌 때마다 톡 (한 바퀴 18번)
        const val MIN_SEC = 0.05 // 폴드8은 한 번 울리는 데 약 45ms 걸린다. 더 촘촘하면 밀려서 늦게 울리거나 빠진다
        const val FULL_SPEED = 700.0 // 이 속도(도/초, 정상 재생의 3.5배)에서 가장 세다
        const val MIN_STRENGTH = 0.5 // 이보다 약하면 손끝에 잘 느껴지지 않는다
        private const val TURN_BACK = 3.0 // 손떨림을 방향 전환으로 보지 않도록 이만큼은 되돌아와야 한다
        private const val TURN_SPEED = 150.0 // 이보다 느리게 돌던 판은 방향을 바꿔도 따로 울리지 않는다
    }

    enum class Kind { NONE, TICK, TURN }

    var strength = 0f
        private set

    private var pos = 0.0
    private var tickPos = 0.0 // 마지막으로 울린 자리
    private var far = 0.0 // 지금 방향으로 가장 멀리 간 자리
    private var dir = 0.0
    private var speed = 0.0
    private var peak = 0.0 // 지금 방향으로 돌던 최고 속도
    private var lastTime = 0.0
    private var lastTick = 0.0

    fun grab(time: Double) {
        pos = 0.0
        tickPos = 0.0
        far = 0.0
        dir = 0.0
        speed = 0.0
        peak = 0.0
        lastTime = time
        lastTick = time
    }

    fun move(time: Double, step: Double): Kind {
        val dt = time - lastTime
        lastTime = time
        pos += step
        if (dt > 0) speed += (abs(step) / dt - speed) * 0.4

        if ((pos - far) * dir >= 0) { // 가던 방향 그대로
            if (step != 0.0) dir = sign(step)
            far = pos
            peak = maxOf(peak, speed)
        } else if (abs(pos - far) >= TURN_BACK) {
            val was = peak
            dir = -dir
            far = pos
            peak = speed
            if (was >= TURN_SPEED) return fire(Kind.TURN, time, was)
        }
        if (abs(pos - tickPos) < GAP || time - lastTick < MIN_SEC) return Kind.NONE
        return fire(Kind.TICK, time, speed)
    }

    private fun fire(kind: Kind, time: Double, speed: Double): Kind {
        tickPos = pos
        lastTick = time
        strength = (MIN_STRENGTH + (1 - MIN_STRENGTH) * (speed / FULL_SPEED).coerceAtMost(1.0).pow(0.6)).toFloat()
        return kind
    }
}

/** [Detents] 가 고른 순간에 실제로 진동을 낸다. 휴대폰의 '터치 진동' 설정을 따른다. */
class Haptics(context: Context) {
    private val vibrator = context.getSystemService(VibratorManager::class.java).defaultVibrator
    private val fine = vibrator.areAllPrimitivesSupported(PRIMITIVE_CLICK)
    private val touch = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
    private val detents = Detents()

    fun grab(time: Double) = detents.grab(time)

    fun move(time: Double, step: Double) {
        val kind = detents.move(time, step)
        if (kind == Detents.Kind.NONE) return
        val turn = kind == Detents.Kind.TURN
        val effect = if (fine) {
            VibrationEffect.startComposition().apply {
                if (turn) addPrimitive(PRIMITIVE_CLICK, 1f) // 두 번을 붙여 한 번의 길고 묵직한 진동으로 만든다
                addPrimitive(PRIMITIVE_CLICK, detents.strength)
            }.compose()
        } else {
            VibrationEffect.createOneShot(if (turn) 30 else 15, (detents.strength * 255).toInt())
        }
        vibrator.vibrate(effect, touch)
    }
}
