package com.weibo.talentintroduction.campaign.service

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MaterialCoverageTest {
    private val entries = mapOf(
        1L to setOf("CV", "PASSPORT", "DEGREE", "EMPLOYMENT"),
        2L to setOf("PASSPORT", "DEGREE"),
        3L to setOf("CV"),
        4L to emptySet()
    )

    @Test fun combinedAndMissingFilters() {
        val selected = MaterialCoverage(entries, "PASSPORT,-EMPLOYMENT")
        assertEquals(setOf(2L), selected.ids)
        assertFalse(selected.accepts(5L))
        val missing = MaterialCoverage(entries, "-PASSPORT")
        assertTrue(missing.exclude)
        assertTrue(missing.accepts(5L))
        assertFalse(missing.accepts(1L))
        assertEquals(setOf(1L), MaterialCoverage(entries, "CORE").ids)
        assertEquals(setOf(3L), MaterialCoverage(entries, "ONLY_CV").ids)
        assertTrue(MaterialCoverage(entries, "FULL").ids.isEmpty())
        assertTrue(MaterialCoverage(entries, "-ANY").accepts(4L))
        assertThrows(IllegalArgumentException::class.java) { MaterialCoverage(entries, "UNKNOWN") }
    }
}
