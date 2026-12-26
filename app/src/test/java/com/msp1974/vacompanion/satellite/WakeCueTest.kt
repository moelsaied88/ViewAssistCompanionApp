package com.msp1974.vacompanion.satellite

import org.junit.Test

class WakeCueTest {
    @Test fun timing() {
        for (onlyWinner in listOf(false, true)) {
            val fast = if (onlyWinner) WakeCue.WON else WakeCue.IMMEDIATE
            check(WakeCue.plan(true, 2000, onlyWinner) == WakeCue.READY)
            check(WakeCue.plan(true, 1, onlyWinner) == WakeCue.READY)
            check(WakeCue.plan(false, 2000, onlyWinner) == fast)
            check(WakeCue.plan(true, 0, onlyWinner) == fast)
        }
    }

    @Test fun readyOnce() {
        for (i in 0..5) {
            val cue = ReadyCue(10)
            val allowed = cue.take(if (i == 1) 11L else 10L, i != 2, i != 3, i == 4, i != 5)
            check(allowed == (i == 0))
            check(!cue.take(10, true, true, false, true))
        }
    }
}
