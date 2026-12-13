package com.aeon.call

import com.aeon.call.NumberParser.ParsedNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoteConsensusTest {

    @Test
    fun locksOnTwoConsistentHighConfidenceFrames() {
        val consensus = VoteConsensus()
        val num = ParsedNumber("13072704676", "2049", true)
        assertNull(consensus.submit(num, 0.85f, 1000L))
        assertEquals(num, consensus.submit(num, 0.90f, 1200L))
    }

    @Test
    fun ignoresVeryLowConfidenceBlurryFrames() {
        val consensus = VoteConsensus()
        val num = ParsedNumber("13072704676", "2049", true)
        assertNull(consensus.submit(num, 0.30f, 1000L))
        assertNull(consensus.submit(num, 0.35f, 1200L))
    }

    @Test
    fun fusesMultiSpotBrokenNeedleDigitsAcrossThreeFrames() {
        val consensus = VoteConsensus()
        // 第1帧错第3位(0->8)，第2帧错第6位(7->1)，第3帧错分机第2位(0->8)
        assertNull(consensus.submit(ParsedNumber("13872704676", "2049", true), 0.85f, 1000L))
        assertNull(consensus.submit(ParsedNumber("13072104676", "2049", true), 0.85f, 1200L))
        val fused = consensus.submit(ParsedNumber("13072704676", "2849", true), 0.85f, 1400L)
        assertEquals(ParsedNumber("13072704676", "2049", true), fused)
    }

    @Test
    fun doesNotFuseCompletelyDifferentNumbers() {
        val consensus = VoteConsensus()
        assertNull(consensus.submit(ParsedNumber("13072704676", "2049", true), 0.9f, 1000L))
        assertNull(consensus.submit(ParsedNumber("13912345678", "8088", true), 0.9f, 1200L))
        assertNull(consensus.submit(ParsedNumber("18866669999", "1234", true), 0.9f, 1400L))
    }
}
