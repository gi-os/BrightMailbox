package com.gios.brightmailbox.auth

/**
 * Signing in to Outlook with a code typed on another device (RFC 8628).
 *
 * The browser route ends with Microsoft redirecting to `com.gios.brightmailbox://…`, and
 * that only works when the browser that showed the consent page is on this phone and
 * hands the link back. When it does not, the user agrees and lands on a blank page, and
 * the app never hears about it (issue 3). This route has no redirect: the phone asks
 * Microsoft for a short code, the user types it at the address shown on any device, and
 * the phone asks the token endpoint until the answer is yes.
 *
 * Everything here is decisions, with no Android and no network in it, so it can be tested
 * as plain values. [AuthManager] does the requests.
 */
object DeviceCode {

    /** What Microsoft hands back when asked for a code. */
    data class Grant(
        /** The long secret the phone polls with. Never shown. */
        val deviceCode: String,
        /** The short code the user types. */
        val userCode: String,
        /** Where they type it. */
        val verificationUri: String,
        /** Seconds until the code stops working. */
        val expiresIn: Int,
        /** Seconds to wait between polls. */
        val interval: Int,
    ) {
        /** The address as a person would type it: no scheme, no trailing slash. */
        val shortUri: String
            get() = verificationUri
                .removePrefix("https://").removePrefix("http://")
                .removePrefix("www.").trimEnd('/')
    }

    /**
     * Build a [Grant] from the response fields, or null when the response is not one.
     *
     * The interval is clamped rather than trusted: a server that says 0 would have the
     * phone hammering the endpoint, and one that says an hour would look like a hang.
     */
    fun grant(
        deviceCode: String?,
        userCode: String?,
        verificationUri: String?,
        expiresIn: Int,
        interval: Int,
    ): Grant? {
        val device = deviceCode?.trim().orEmpty()
        val user = userCode?.trim().orEmpty()
        val uri = verificationUri?.trim().orEmpty()
        if (device.isEmpty() || user.isEmpty()) return null
        if (!uri.startsWith("https://")) return null
        return Grant(
            deviceCode = device,
            userCode = user,
            verificationUri = uri,
            expiresIn = if (expiresIn > 0) expiresIn else DEFAULT_EXPIRY,
            interval = interval.coerceIn(MIN_INTERVAL, MAX_INTERVAL),
        )
    }

    /** What to do after one poll that did not return tokens. */
    sealed interface Step {
        /** Not yet. Ask again after [seconds]. */
        data class Wait(val seconds: Int) : Step
        /** It is over. [why] is the sentence the user reads. */
        data class Stop(val why: String) : Step
    }

    /**
     * Decide the next step from the token endpoint's `error`.
     *
     * [elapsed] is how many seconds have been spent waiting so far, so the phone stops by
     * its own count even if the server never says `expired_token`.
     */
    fun next(error: String?, interval: Int, elapsed: Int, expiresIn: Int): Step {
        val wait = interval.coerceIn(MIN_INTERVAL, MAX_INTERVAL)
        val step = when (error?.trim().orEmpty()) {
            "authorization_pending" -> Step.Wait(wait)
            // The server is asking for more room. RFC 8628 says five seconds more, kept.
            "slow_down" -> Step.Wait((wait + 5).coerceAtMost(MAX_INTERVAL))
            "expired_token", "code_expired" -> Step.Stop(EXPIRED)
            "access_denied", "authorization_declined" -> Step.Stop("Sign-in was declined.")
            "bad_verification_code" -> Step.Stop("That code was not accepted. Get a new one.")
            /*
             * The registration has "Allow public client flows" off. Nothing the person
             * holding the phone can fix, so say whose move it is.
             */
            "invalid_client", "unauthorized_client" -> Step.Stop(NOT_ON)
            "invalid_grant" -> Step.Stop("That code can't be used any more. Get a new one.")
            // A dropped connection or a 5xx: nothing was decided, so keep asking.
            "" -> Step.Wait(wait)
            else -> Step.Stop("Sign-in didn't complete.")
        }
        if (step is Step.Wait && elapsed + step.seconds > expiresIn) return Step.Stop(EXPIRED)
        return step
    }

    /** Why asking for a code failed, before there was anything to wait on. */
    fun refused(error: String?): String = when (error?.trim().orEmpty()) {
        "invalid_client", "unauthorized_client" -> NOT_ON
        else -> "Could not get a code."
    }

    const val NOT_ON = "Sign-in by code is not turned on for this build."
    const val EXPIRED = "The code ran out. Get a new one."
    private const val DEFAULT_EXPIRY = 900
    private const val MIN_INTERVAL = 2
    private const val MAX_INTERVAL = 30
}
