package com.wangzan101.mika.core.uistate

import com.wangzan101.mika.core.uistate.tools.gestureEndpoints
import org.junit.Assert.assertEquals
import org.junit.Test

class GestureEndpointsTest {
    @Test fun fingerDirectionAndDistance() {
        assertEquals(listOf(500, 800, 500, 200), gestureEndpoints("up", 600, 500, 500))
        assertEquals(listOf(500, 200, 500, 800), gestureEndpoints("down", 600, 500, 500))
        assertEquals(listOf(800, 500, 200, 500), gestureEndpoints("left", 600, 500, 500))
        assertEquals(listOf(200, 500, 800, 500), gestureEndpoints("right", 600, 500, 500))
    }
    @Test fun clampedInsideEdges() {
        assertEquals(listOf(500, 949, 500, 50), gestureEndpoints("up", 900, 500, 500))
        assertEquals(listOf(50, 500, 949, 500), gestureEndpoints("right", 900, 500, 500))
    }
}
