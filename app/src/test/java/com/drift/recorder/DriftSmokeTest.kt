package com.drift.recorder

import org.junit.Assert.assertEquals
import org.junit.Test

class DriftSmokeTest {
    @Test
    fun pcmByteOffsetAlignsToTwoBytesPerSampleAt16kHz() {
        val bytesPerMs = 32L // 16,000 samples/sec * 2 bytes / 1000 ms
        val offset = (1250L * bytesPerMs) and -2L
        assertEquals(40_000L, offset)
        assertEquals(0L, offset % 2L)
    }

    @Test
    fun semverToVersionCodeFormula() {
        val major = 1
        val minor = 2
        val patch = 3
        val versionCode = major * 10000 + minor * 100 + patch
        assertEquals(10203, versionCode)
    }
}
