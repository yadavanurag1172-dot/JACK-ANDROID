package com.anurag.jack.model

import java.io.File
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectedTestDataRetentionTest {
    @Test fun connectedTestsMustKeepInstalledAppAndPrivateModels() {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val properties = Properties().apply {
            File(root, "gradle.properties").inputStream().use { load(it) }
        }
        assertEquals("Connected tests must not uninstall JACK and erase imported models", "true",
            properties.getProperty("android.injected.androidTest.leaveApksInstalledAfterRun"))
    }
}
