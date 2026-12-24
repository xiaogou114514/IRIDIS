package com.mobiinfer.demo

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HtpProbeLogTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun freshQualcommLaunchProvidesPendingMarkerPath() {
        val decision = HtpProbeLog(folder.root).resolve(mediaTek = false)
        assertTrue(decision.allowHtp)
        assertFalse(decision.interruptedProbeFallback)
        assertEquals(File(folder.root, "htp-probe.pending").absolutePath, decision.probePath)
    }

    @Test fun interruptedProbeDisablesHtpUntilExplicitReset() {
        val log = HtpProbeLog(folder.root)
        log.pending.writeText("probe started")
        val decision = HtpProbeLog(folder.root).resolve(mediaTek = false)
        assertFalse(decision.allowHtp)
        assertEquals("", decision.probePath)
        assertTrue(decision.interruptedProbeFallback)
        assertTrue(log.clearInterruptedProbe())
        assertTrue(HtpProbeLog(folder.root).resolve(mediaTek = false).allowHtp)
    }

    @Test fun mediatekAlwaysSkipsQualcommHtpProbe() {
        val decision = HtpProbeLog(folder.root).resolve(mediaTek = true)
        assertFalse(decision.allowHtp)
        assertEquals("", decision.probePath)
        assertFalse(decision.interruptedProbeFallback)
    }

    @Test fun completedMarkerIsDiagnosticOnly() {
        File(folder.root, "htp-probe.pending.done").writeText("HTP0 usable=1")
        val log = HtpProbeLog(folder.root)
        assertTrue(log.resolve(mediaTek = false).allowHtp)
        assertTrue(log.diagnosticText().contains("completed"))
    }
}
