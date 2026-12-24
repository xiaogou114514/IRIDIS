package com.iris.localai.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class MobiInferQwen4PolicyTest {
    @Test fun contextCeilingsMatchUpstreamRamTiers() {
        assertEquals(1_048_576, MobiInferQwen4Policy.maxContextSize(16_000_000_000L, false))
        assertEquals(262_144, MobiInferQwen4Policy.maxContextSize(12_000_000_000L, false))
        assertEquals(65_536, MobiInferQwen4Policy.maxContextSize(10_000_000_000L, false))
        assertEquals(32_768, MobiInferQwen4Policy.maxContextSize(8_000_000_000L, false))
    }

    @Test fun lowVmemQwen4UsesTheHybridThirtyTwoKCeiling() {
        assertEquals(32_768, MobiInferQwen4Policy.maxContextSize(16_000_000_000L, true))
        assertEquals(32_768, MobiInferQwen4Policy.maxContextSize(8_000_000_000L, true))
    }

    @Test fun contextIsClampedAndSnappedToOneKSteps() {
        assertEquals(16_384, MobiInferQwen4Policy.alignContextSize(16_100, 65_536))
        assertEquals(65_536, MobiInferQwen4Policy.alignContextSize(90_000, 65_536))
        assertEquals(1_024, MobiInferQwen4Policy.alignContextSize(128, 32_768))
    }

    @Test fun memoryBudgetMatchesUpstreamElasticAndDefaultModes() {
        assertEquals(12_800, MobiInferQwen4Policy.effectiveMemoryBudgetMb(16_000_000_000L, true))
        assertEquals(10_200, MobiInferQwen4Policy.effectiveMemoryBudgetMb(16_000_000_000L, false))
        assertEquals(3_800, MobiInferQwen4Policy.effectiveMemoryBudgetMb(0L, true))
    }
}
