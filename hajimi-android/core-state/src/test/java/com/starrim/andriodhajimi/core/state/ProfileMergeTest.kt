package com.starrim.andriodhajimi.core.state

import org.junit.Assert.*
import org.junit.Test

class ProfileMergeTest {
    private fun row(name: String) = """{"id":"a","name":"$name","key":"fixture"}"""
    private fun data(name: String) = """{"quotas":[${row(name)}],"nodes":[]}"""
    private val empty = """{"quotas":[],"nodes":[]}"""
    @Test fun mergesInBothDirections() {
        val first = ProfileMerge.plan(data("a"), empty, "{}")
        assertTrue(first.pcChanged)
        assertFalse(first.phoneChanged)
        assertFalse(first.baseline.contains("fixture"))
        assertEquals(data("b"), ProfileMerge.plan(data("a"),data("b"),first.baseline).result)
        assertEquals(data("c"), ProfileMerge.plan(data("c"),data("a"),first.baseline).result)
        assertEquals(data("a"), ProfileMerge.plan(empty,data("a"),first.baseline).result)
    }
    @Test fun concurrentEditsRequireMatchingConfirmation() {
        val x = ProfileMerge.plan(data("a"),data("b"),"{}")
        assertEquals(1,x.conflicts)
        assertEquals(data("a"), ProfileMerge.plan(data("a"),data("b"),"{}",x.ticket,true).result)
        assertEquals(1,ProfileMerge.plan(data("a"),data("c"),"{}",x.ticket,true).conflicts)
    }
    @Test fun defaultsDoNotOverrideConfiguredKeys() {
        val x = ProfileMerge.plan(data("a"),data("b").replace("fixture",""),"{}")
        assertEquals(0,x.conflicts)
        assertEquals(data("a"), x.result)
    }
}
