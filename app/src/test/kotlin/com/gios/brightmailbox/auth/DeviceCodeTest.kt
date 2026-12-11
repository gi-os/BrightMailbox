package com.gios.brightmailbox.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The code sign-in is a loop that asks a server the same question until the answer
 * changes, so the cases that matter are the ones where it must stop, and the ones where
 * it must not.
 */
class DeviceCodeTest {

    private fun wait(error: String?, interval: Int = 5, elapsed: Int = 0, expires: Int = 900): Int =
        (DeviceCode.next(error, interval, elapsed, expires) as? DeviceCode.Step.Wait)?.seconds
            ?: throw AssertionError("expected Wait for $error, got ${DeviceCode.next(error, interval, elapsed, expires)}")

    private fun stop(error: String?, interval: Int = 5, elapsed: Int = 0, expires: Int = 900): String =
        (DeviceCode.next(error, interval, elapsed, expires) as? DeviceCode.Step.Stop)?.why
            ?: throw AssertionError("expected Stop for $error")

    /* --------------------------------------------------------------------- grant */

    @Test fun `a full response becomes a grant`() {
        val g = DeviceCode.grant("long-secret", "ABCD1234", "https://microsoft.com/devicelogin", 900, 5)!!
        assertEquals("long-secret", g.deviceCode)
        assertEquals("ABCD1234", g.userCode)
        assertEquals(900, g.expiresIn)
        assertEquals(5, g.interval)
    }

    @Test fun `the address is shown without scheme, www or trailing slash`() {
        assertEquals(
            "microsoft.com/devicelogin",
            DeviceCode.grant("d", "U", "https://microsoft.com/devicelogin", 900, 5)!!.shortUri,
        )
        assertEquals(
            "microsoft.com/link",
            DeviceCode.grant("d", "U", "https://www.microsoft.com/link/", 900, 5)!!.shortUri,
        )
    }

    @Test fun `a response with no code is not a grant`() {
        assertNull(DeviceCode.grant("", "ABCD1234", "https://microsoft.com/devicelogin", 900, 5))
        assertNull(DeviceCode.grant("d", "  ", "https://microsoft.com/devicelogin", 900, 5))
        assertNull(DeviceCode.grant(null, null, null, 0, 0))
    }

    @Test fun `an address that is not https is refused`() {
        assertNull(DeviceCode.grant("d", "U", "http://microsoft.com/devicelogin", 900, 5))
        assertNull(DeviceCode.grant("d", "U", "javascript:alert(1)", 900, 5))
        assertNull(DeviceCode.grant("d", "U", "", 900, 5))
    }

    @Test fun `a zero or huge interval is clamped`() {
        assertEquals(2, DeviceCode.grant("d", "U", "https://x.test/", 900, 0)!!.interval)
        assertEquals(30, DeviceCode.grant("d", "U", "https://x.test/", 900, 3600)!!.interval)
    }

    @Test fun `a missing lifetime falls back to fifteen minutes`() {
        assertEquals(900, DeviceCode.grant("d", "U", "https://x.test/", 0, 5)!!.expiresIn)
    }

    /* ---------------------------------------------------------------------- next */

    @Test fun `pending keeps the same interval`() {
        assertEquals(5, wait("authorization_pending"))
    }

    @Test fun `slow_down adds five seconds and stays under the cap`() {
        assertEquals(10, wait("slow_down", interval = 5))
        assertEquals(30, wait("slow_down", interval = 28))
    }

    @Test fun `a dropped connection keeps asking`() {
        assertEquals(5, wait(""))
        assertEquals(5, wait(null))
    }

    @Test fun `an expired code stops`() {
        assertEquals(DeviceCode.EXPIRED, stop("expired_token"))
        assertEquals(DeviceCode.EXPIRED, stop("code_expired"))
    }

    @Test fun `the phone stops by its own count when the server never says expired`() {
        assertEquals(5, wait("authorization_pending", elapsed = 890, expires = 900))
        assertEquals(DeviceCode.EXPIRED, stop("authorization_pending", elapsed = 896, expires = 900))
        assertEquals(DeviceCode.EXPIRED, stop("", elapsed = 900, expires = 900))
    }

    @Test fun `declining stops with its own sentence`() {
        assertEquals("Sign-in was declined.", stop("access_denied"))
        assertEquals("Sign-in was declined.", stop("authorization_declined"))
    }

    @Test fun `a registration without public client flows says so`() {
        assertEquals(DeviceCode.NOT_ON, stop("invalid_client"))
        assertEquals(DeviceCode.NOT_ON, stop("unauthorized_client"))
        assertEquals(DeviceCode.NOT_ON, DeviceCode.refused("unauthorized_client"))
    }

    @Test fun `an error nobody planned for stops and does not loop`() {
        assertTrue(DeviceCode.next("something_new", 5, 0, 900) is DeviceCode.Step.Stop)
        assertEquals("Could not get a code.", DeviceCode.refused("something_new"))
        assertEquals("Could not get a code.", DeviceCode.refused(null))
    }
}
