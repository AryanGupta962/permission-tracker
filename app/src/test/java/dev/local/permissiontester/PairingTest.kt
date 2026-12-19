package dev.local.permissiontester

import org.junit.Assert.*
import org.junit.Test

class PairingTest {
    @Test fun newPairingRequiresExplicitResourceChoices() {
        assertEquals(SharePrefs(false, false, false, false, false, false), SharePrefs())
    }

    @Test fun feedsRequireBothConsentAndCurrentPermission() {
        val checks = listOf(
            Result("Contacts", Status.GRANTED, ""),
            Result("Approximate location", Status.DENIED, ""),
            Result("Photo or video", Status.GRANTED, ""),
            Result("SMS", Status.GRANTED, "")
        )
        assertTrue(SharePrefs().approvedKinds(checks).isEmpty())
        val choices = SharePrefs(location = true, files = true, sms = true)
        val expected = if (BuildConfig.BASIC) setOf("files") else setOf("files", "sms")
        assertEquals(expected, choices.approvedKinds(checks))
        assertTrue(choices.approvedKinds(emptyList()).isEmpty())
    }

    @Test fun pairingIsHttpsOnlyAndTimeLimited() {
        val expiry = 1900000000000L
        val link = "https://dashboard.example/#" + "a".repeat(32) + ".$expiry." +
            "b".repeat(64) + "." + "c".repeat(43)
        assertEquals("dashboard.example", parsePairing(link, expiry - 900000)?.host)
        assertNull(parsePairing(link, expiry))
        assertNull(parsePairing(link.replace("https", "http"), expiry - 10))
        assertNull(parsePairing(link.replace("dashboard", "dashboard@other"), expiry - 10))
    }

    @Test fun permanentPairingAcceptedWithoutExpiryLimit() {
        val permLink = "https://dashboard.example/#" + "a".repeat(32) + ".$PERMANENT_EXPIRY." +
            "b".repeat(64) + "." + "c".repeat(43)
        val parsed = parsePairing(permLink, 1900000000000L)
        assertNotNull(parsed)
        assertEquals("dashboard.example", parsed?.host)
        assertTrue(parsed?.permanent == true)
    }
}
