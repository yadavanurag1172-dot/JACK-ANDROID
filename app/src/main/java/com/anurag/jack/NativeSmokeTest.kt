package com.anurag.jack

/** Explicit diagnostic only: no model, inference, or changes to chat behavior. */
object NativeSmokeTest {
    init {
        System.loadLibrary("jack_native")
    }

    external fun check(): String
}
