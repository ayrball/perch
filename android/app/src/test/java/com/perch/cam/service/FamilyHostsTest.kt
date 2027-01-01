package com.perch.cam.service

import org.junit.Assert.*
import org.junit.Test

class FamilyHostsTest {
    @Test fun codeChangesOnlyReplaceAffectedHosts() {
        val stopped = mutableListOf<Any>()
        val hosts = FamilyHosts(start = { _, _, _ -> Any() }, stop = { stopped.add(it) })
        hosts.update("test", 8080, setOf("a", "b"))
        val a = requireNotNull(hosts["a"])
        val b = requireNotNull(hosts["b"])
        hosts.update("test", 8080, setOf("b", "c"))
        assertSame(b, hosts["b"])
        assertNull(hosts["a"])
        assertEquals(listOf(a), stopped)
        val c = requireNotNull(hosts["c"])
        hosts.update("test", 8081, setOf("b"))
        assertTrue(stopped.containsAll(listOf(b, c)))
        val moved = requireNotNull(hosts["b"])
        assertNotSame(b, moved)
        hosts.update("new", 8081, setOf("b"))
        assertTrue(moved in stopped)
        val last = requireNotNull(hosts["b"])
        hosts.update(null, 8081, setOf("b"))
        hosts.clear()
        assertNull(hosts["b"])
        assertEquals(5, stopped.size)
        assertTrue(last in stopped)
    }
}
