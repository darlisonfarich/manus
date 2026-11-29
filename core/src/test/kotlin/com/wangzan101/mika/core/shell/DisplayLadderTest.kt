package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The build-55 display ladder, in the owner's order: full resolution first, a full-resolution
 * reserve second, half resolution only as the last resort. A fake creator refuses the first rungs
 * so the walk's order is proved without a device.
 */
class DisplayLadderTest {

    @Test fun planIsFullThenReserveFullThenHalf() {
        val plan = DisplayLadder.plan(36, 1268, 2756, 520)
        assertEquals(listOf("full", "full", "full", "reserve", "half"), plan.map { it.tier })
        // Rungs 1 and 2 are all at the device's real size.
        for (attempt in plan.dropLast(1)) {
            assertEquals(1268, attempt.width)
            assertEquals(2756, attempt.height)
            assertEquals(520, attempt.dpi)
        }
        // The reserve asks for its own set (touch, no rotation); the half rung halves every dimension.
        assertEquals(InAppDisplayFlags.reserve(), plan[3].flags)
        val half = plan.last()
        assertEquals(634, half.width)
        assertEquals(1378, half.height)
        assertEquals(260, half.dpi)
        assertEquals(InAppDisplayFlags.candidates(36).first(), half.flags)
    }

    @Test fun planOnOlderSdkKeepsTheSameOrder() {
        val plan = DisplayLadder.plan(30, 1080, 2400, 440)
        assertEquals(listOf("full", "full", "reserve", "half"), plan.map { it.tier })
        assertEquals(540, plan.last().width)
        assertEquals(1200, plan.last().height)
    }

    @Test fun reserveKeepsOwnContentOnlyTouchAndDestroy() {
        // PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL.
        // OWN_CONTENT_ONLY is what keeps the reserve a private display instead of an
        // auto-mirror one (which needs the capture permission an ordinary app lacks).
        assertEquals((1 shl 0) or (1 shl 3) or (1 shl 6) or (1 shl 8), InAppDisplayFlags.reserve())
    }

    @Test fun everyPlanAttemptIsOwnContentOnlyAndPublic() {
        // A public display without OWN_CONTENT_ONLY is an auto-mirror display and is
        // refused with SecurityException: no rung of the ladder may ask for one, on any SDK.
        for (sdk in listOf(30, 33, 34, 36)) {
            for (attempt in DisplayLadder.plan(sdk, 1268, 2756, 520)) {
                assertTrue("sdk=$sdk tier=${attempt.tier} flags=0x${attempt.flags.toString(16)}",
                    attempt.flags and (1 shl 3) != 0)
                assertTrue("sdk=$sdk tier=${attempt.tier} flags=0x${attempt.flags.toString(16)}",
                    attempt.flags and (1 shl 0) != 0)
            }
        }
    }

    @Test fun reserveDiffersFromEveryCandidateSet() {
        // The plan dedupes by (flags, width, height): a reserve equal to any candidate set
        // would be silently erased and the rung would not exist. Dropping rotation while
        // keeping touch keeps it distinct on every SDK.
        for (sdk in listOf(30, 33, 36)) {
            val reserve = InAppDisplayFlags.reserve()
            for (candidate in InAppDisplayFlags.candidates(sdk)) {
                assertTrue("sdk=$sdk reserve must differ from candidate 0x${candidate.toString(16)}",
                    reserve != candidate)
            }
            assertTrue("sdk=$sdk reserve must keep DESTROY_CONTENT_ON_REMOVAL",
                reserve and (1 shl 8) != 0)
        }
    }

    @Test fun walkStopsAtTheFirstAcceptedAttempt() {
        val plan = DisplayLadder.plan(36, 1268, 2756, 520)
        val seen = mutableListOf<DisplayAttempt>()
        val win = DisplayLadder.walk(plan) { attempt -> seen += attempt; 42 }
        assertEquals(42, win!!.displayId)
        assertEquals(0, win.index)
        assertEquals(listOf(plan.first()), seen)
    }

    @Test fun walkReachesTheHalfRungOnlyAfterFullAndReserveRefuse() {
        val plan = DisplayLadder.plan(36, 1268, 2756, 520)
        val seen = mutableListOf<DisplayAttempt>()
        // Refuse the three full sets and the full reserve; accept only the half rung.
        val win = DisplayLadder.walk(plan) { attempt ->
            seen += attempt
            if (attempt.tier == DisplayLadder.TIER_HALF) 7 else -1
        }
        assertEquals(plan, seen)
        assertEquals(DisplayLadder.TIER_HALF, win!!.attempt.tier)
        assertEquals(plan.lastIndex, win.index)
        assertEquals(7, win.displayId)
    }

    @Test fun walkReturnsNullWhenEveryRungRefuses() {
        val plan = DisplayLadder.plan(36, 1268, 2756, 520)
        var calls = 0
        val win = DisplayLadder.walk(plan) { calls++; -1 }
        assertNull(win)
        assertEquals(plan.size, calls)
    }

    @Test fun halfNeverDropsBelowOne() {
        assertEquals(634, DisplayLadder.half(1268))
        assertEquals(1378, DisplayLadder.half(2756))
        assertEquals(1, DisplayLadder.half(3))
        assertEquals(1, DisplayLadder.half(1))
    }
}
