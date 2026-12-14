package us.fusscam.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.fusscam.app.data.ApiErrors
import us.fusscam.app.data.ApiException

class ApiErrorsTests {

    /** The sentence without the code in brackets. */
    private fun advice(code: String, status: Int = 0): String =
        ApiErrors.friendly(code, code, status).substringBeforeLast(" (")

    @Test
    fun apiErrorsExplainPairingAndInviteCodes() {
        assertEquals(
            "That code was not recognised. Check it, or ask for a new one. (pair_code_not_found)",
            ApiErrors.friendly("pair_code_not_found"),
        )
        // The server's "error" field is sometimes a phrase. It is still a code: it gets advice and stays visible.
        val missing = ApiErrors.friendly("pair_code required", "pair_code required", 400)
        assertEquals(advice("pair_code_not_found"), missing.substringBeforeLast(" ("))
        assertTrue(missing.endsWith(" (pair_code required)"))
        assertEquals(advice("pair_code_not_found"), advice("invite_not_found"))

        val expired = advice("pair_code_expired")
        assertTrue(expired.contains("expired"))
        assertEquals(expired, advice("invite_expired"))
        assertEquals(expired, advice("share_expired"))

        assertTrue(advice("recipient_hash_mismatch").contains("different email address"))
        assertTrue(advice("share_revoked").contains("withdrawn"))
        assertTrue(advice("camera_not_found_or_not_owner").contains("no longer exists"))
        assertEquals(advice("camera_not_found"), advice("share_not_found"))
        assertTrue(advice("invalid_friend_email", 400).contains("email address"))
        assertEquals(advice("invalid_friend_email"), advice("domain_no_mx"))
    }

    @Test
    fun apiErrorsExplainStreamRefusals() {
        val noRelay = advice("not_vip", 403)
        assertTrue(noRelay.contains("Relay streaming is not available"))
        assertEquals(noRelay, advice("vip_relay_denied", 403))
        assertEquals(noRelay, advice("global_ws_fmp4_disabled", 403))
        assertTrue(advice("daily_quota_exhausted", 429).contains("used up"))
        assertTrue(advice("monthly_hard_cap_reached", 429).contains("month"))

        val crowded = advice("room_viewer_limit_reached", 429)
        assertTrue(crowded.contains("Too many viewers"))
        assertEquals(crowded, advice("max_concurrent_reached", 429))

        assertTrue(advice("no_camera_access", 403).contains("no longer have access"))
        assertTrue(advice("channel_not_allowed").contains("not shared with you"))
        assertTrue(advice("invalid_or_expired_ticket", 401).contains("try again"))
    }

    @Test
    fun apiErrorsKeepUnknownCodesVisibleAndReadBareStatuses() {
        assertEquals("The request was refused. (brand_new_code)", ApiErrors.friendly("brand_new_code"))
        assertTrue(ApiErrors.friendly("http_503").contains("server had a problem"))
        assertTrue(ApiErrors.friendly("brand_new_code", "brand_new_code", 502).contains("server had a problem"))
        assertTrue(ApiErrors.friendly("http_429").contains("Too many attempts"))
        assertTrue(ApiErrors.friendly("pair_rate_limited", "pair_rate_limited", 429).contains("Too many attempts"))

        // A hostile or broken reply must not flood the screen.
        val huge = "x".repeat(5000)
        assertTrue(ApiErrors.friendly(huge, huge, 400).length < 200)
        assertTrue(ApiErrors.friendly("x", "y".repeat(5000)).length < 300)

        // A real sentence from the server is better than anything written here.
        assertEquals("A real sentence from the server.", ApiErrors.friendly("x", "A real sentence from the server."))
        assertTrue(ApiErrors.friendly("").isNotBlank())
    }

    @Test
    fun apiErrorsDescribeConnectionFailuresWithoutJavaText() {
        assertEquals(
            "Can't reach Fuss-Cam. Check your connection.",
            ApiErrors.describe(java.net.UnknownHostException("fuss-cam.us"), "Unlink failed"),
        )
        // Not a network problem and not a server answer: the caller's own words are the best there is.
        assertEquals("Unlink failed", ApiErrors.describe(IllegalArgumentException("Invalid camera ID"), "Unlink failed"))
        assertTrue(
            ApiErrors.describe(ApiException(404, "camera_not_found", "camera_not_found"), "Unlink failed")
                .endsWith(" (camera_not_found)")
        )
        val renewal = "Could not refresh your sign-in. Check your connection and try again."
        assertEquals(renewal, ApiErrors.describe(ApiException(503, "session_renewal_failed", renewal), "Unlink failed"))
    }
}
