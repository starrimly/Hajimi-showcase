package com.starrim.andriodhajimi.core.state

import org.junit.Assert.*
import org.junit.Test

class AlertPolicyTest {
    @Test fun crossingMidnightAndBoundaries() {
        val p = AlertPolicy(quiet = true)
        assertTrue(p.inWindow(23))
        assertTrue(p.inWindow(1))
        assertFalse(p.inWindow(7))
        assertFalse(p.inWindow(22))
        assertFalse(p.copy(endHour = 23).inWindow(23))
        assertTrue(p.copy(startHour = 3).inWindow(4))
        assertFalse(AlertPolicy().inWindow(1))
    }
    @Test fun explicitRulesAndAttention() {
        val p = AlertPolicy(quiet = true, rules = mapOf(AlertKind.VPS to Delivery.RECORD))
        assertEquals(Delivery.RECORD, p.decide(AlertKind.VPS, 2, false))
        assertEquals(Delivery.RECORD, p.decide(AlertKind.DONE, 12, true))
        assertEquals(Delivery.NORMAL, p.decide(AlertKind.WAIT, 12, true))
        assertEquals(Delivery.SILENT, p.decide(AlertKind.FAILURE, 1, true))
        assertEquals(Delivery.NORMAL, p.decide(AlertKind.DONE, 12, false))
    }
    @Test fun separateGroups() {
        fun kind(key: String) = AlertKind.of(HajimiAlertRecord("id", 123, AlertSeverity.WARN, AlertSource.PC, "t","",key))
        assertEquals(AlertKind.WAIT, kind("hook:id:waiting"))
        assertEquals(AlertKind.LINK, kind("pc:auth"))
        assertEquals(AlertKind.POWER, kind("power:pc"))
        assertEquals(AlertKind.FAILURE, kind("hook:id:failed"))
        assertEquals(AlertKind.values().size, AlertKind.values().map { it.notificationId }.distinct().size)
    }
    @org.junit.Test fun conditionAppliesOnlyToSelectedEvents() {
        val policy = AlertPolicy(quiet = true, rules = mapOf(AlertKind.VPS to Delivery.RECORD),
            conditions = mapOf(AlertKind.VPS to RuleCondition.AT_PC))
        org.junit.Assert.assertEquals(Delivery.RECORD, policy.decide(AlertKind.VPS, 12, true))
        org.junit.Assert.assertEquals(Delivery.NORMAL, policy.decide(AlertKind.VPS, 12, false))
        org.junit.Assert.assertEquals(Delivery.SILENT, policy.decide(AlertKind.VPS, 23, false))
        org.junit.Assert.assertEquals(Delivery.NORMAL, policy.decide(AlertKind.FAILURE, 12, true))
    }
}
