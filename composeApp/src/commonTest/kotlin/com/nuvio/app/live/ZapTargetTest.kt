package com.nuvio.app.live

import kotlin.test.Test
import kotlin.test.assertEquals

class ZapTargetTest {
    @Test fun rapidTapsAccumulateWithoutRendering() {
        var index = 22
        repeat(3) { index = zapTarget(index, 1, 559, emptyList()) }
        assertEquals(25, index)
        repeat(3) { index = zapTarget(index, -1, 559, emptyList()) }
        assertEquals(22, index)
        assertEquals(558, zapTarget(0, -1, 559, emptyList()))
        assertEquals(0, zapTarget(558, 1, 559, emptyList()))
        val favorites = listOf(3, 7, 23)
        assertEquals(23, zapTarget(3, -1, 559, favorites))
        assertEquals(3, zapTarget(23, 1, 559, favorites))
    }
}
