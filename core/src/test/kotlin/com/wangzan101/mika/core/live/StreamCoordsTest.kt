package com.wangzan101.mika.core.live

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamCoordsTest {
    @Test fun streamSizeCapsShortSideNoUpscale() {
        assertEquals(StreamCoords.Size(540, 1200), StreamCoords.streamSize(StreamCoords.Size(1080, 2400)))
        assertEquals(StreamCoords.Size(320, 240), StreamCoords.streamSize(StreamCoords.Size(320, 240)))
    }
    @Test fun roundTripCornersAndCenter() {
        val stream = StreamCoords.Size(540, 1200); val device = StreamCoords.Size(1080, 2400)
        assertEquals(StreamCoords.Point(0, 0), StreamCoords.toDevice(StreamCoords.Point(0, 0), stream, device))
        assertEquals(StreamCoords.Point(1079, 2399), StreamCoords.toDevice(StreamCoords.Point(539, 1199), stream, device))
        val c = StreamCoords.toDevice(StreamCoords.Point(270, 600), stream, device)
        assertEquals(StreamCoords.Point(270, 600), StreamCoords.toStream(c, device, stream))
    }
    @Test fun clampsOutOfRange() {
        val s = StreamCoords.Size(100, 100)
        assertEquals(StreamCoords.Point(99, 0), StreamCoords.toDevice(StreamCoords.Point(9999, -5), s, s))
        assertEquals(StreamCoords.Point(999, 0), StreamCoords.normalizedToDevice(999, 0, StreamCoords.Size(1000, 500)))
    }
}
