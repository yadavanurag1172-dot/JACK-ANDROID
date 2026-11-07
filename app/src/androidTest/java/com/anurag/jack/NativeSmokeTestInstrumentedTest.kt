package com.anurag.jack

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSmokeTestInstrumentedTest {
    @Test
    fun loadsLibraryAndCallsLlamaCpp() {
        assertEquals("JACK native OK: llama.cpp mmap supported", NativeSmokeTest.check())
    }
}
