package dev.local.permissiontester

import dev.local.permissiontester.Status.*
import org.junit.Assert.*
import org.junit.Test

class CompatibilityTest {
    @Test fun denialIsNotEvidenceOfPolicy() {
        assertEquals(DENIED, permissionStatus(true, false, false))
        assertEquals(DENIED, permissionStatus(true, false, null))
        assertEquals(RESTRICTED, permissionStatus(true, false, true))
    }

    @Test fun grantThenRevoke() {
        assertEquals(GRANTED, permissionStatus(true, true, null))
        assertEquals(DENIED, permissionStatus(true, false, false))
    }

    @Test fun missingHardwareOverridesPermission() {
        assertEquals(UNSUPPORTED, permissionStatus(false, true, null))
        assertEquals(UNSUPPORTED, permissionStatus(false, false, false))
    }

    @Test fun pickerCancellationAndRevocationAreDistinct() {
        assertEquals(EMPTY, selectionStatus(true, null))
        assertEquals(UNSUPPORTED, selectionStatus(false, null))
        assertEquals(GRANTED, selectionStatus(true, true))
        assertEquals(DENIED, selectionStatus(true, false))
    }

    @Test fun reportContainsDeviceTimeAndEveryCheck() {
        val checks = Status.entries.map { Result("check ${it.name}", it, "test") }
        val body = report("Demo API 35", "2026-12-18", checks)
        assertTrue(body.contains("Demo API 35"))
        assertTrue(body.contains("2026-12-18"))
        checks.forEach { assertTrue(body.contains("${it.name}: ${it.status.label}")) }
        assertFalse(body.contains("content://"))
    }
}
