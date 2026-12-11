package com.gios.brightmailbox.auth

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.gios.brightmailbox.BuildConfig
import com.gios.brightmailbox.mail.Imap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** The refresh token was revoked or expired; only fresh consent will fix it. */
class ReauthRequired(val accountId: String, message: String) : IOException(message)

/**
 * One signed-in mailbox.
 *
 * [name] is the user's own word for it and is usually empty. It exists because the
 * provider's name stops identifying an account the moment there are two of them: a row
 * stamped "gmail" twice says nothing about which mailbox a letter came to. "work",
 * "mum's", "the band" do.
 */
data class Account(
    val id: String,
    val service: Service,
    val email: String,
    val name: String = "",
    /**
     * What to call the provider when the service cannot say.
     *
     * [Service.IMAP] is every mailbox that is not Gmail or Outlook, so its own label is
     * the useless word "mail". A mailbox added as Fastmail should say fastmail, and one
     * typed in by hand should say whatever its host is called.
     */
    val provider: String = "",
) {
    /** The provider, for the setup screen, which is talking about services not mailboxes. */
    val label: String get() = provider.ifBlank { service.label }

    /** What to call this account anywhere it is named. The user's word wins. */
    val word: String get() = name.ifBlank { label }

    /** Full identification, for the settings list. */
    val title: String get() = name.ifBlank { email }
}

/**
 * Credentials for both mailboxes: an app password for Gmail, OAuth for Outlook.
 *
 * Only Microsoft reaches the OAuth code below. Gmail lost its OAuth path in v2 because
 * every Google scope that can read mail is restricted and capped at 100 users — see
 * [Service]. What remains here for Google is a stored app password and nothing else.
 *
 * Hand-rolled because AppAuth cannot sign in on a Light Phone III — confirmed on
 * hardware. Its BrowserSelector enumerates browsers through PackageManager and keeps
 * only those whose intent filter claims CATEGORY_BROWSABLE *and* the bare http scheme
 * with no host, its definition of a "full browser". The LightOS browser fails that test,
 * the candidate list comes back empty, and the library throws ActivityNotFoundException
 * before making a single request. AnyBrowserMatcher does not help: the matcher filters a
 * list that is already empty.
 *
 * A plain ACTION_VIEW intent has neither restriction — implicit launches do not consult
 * package visibility, and any activity that handles an https URL will take it. So the
 * flow is PKCE plus ACTION_VIEW plus a custom-scheme redirect back into MainActivity.
 *
 * Reach for ACTION_VIEW before any OAuth library on LightOS.
 *
 * The browser can also be skipped entirely: see [adopt] and scripts/authorize.py, the
 * same scan-a-credential-in trick every other app here uses.
 */
class AuthManager(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("brightmailbox_auth", Context.MODE_PRIVATE)
    private val lock = Mutex()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** The scheme is the package name; the shape after it differs per service. */
    private fun redirectFor(s: Service): String =
        s.redirectUri(BuildConfig.OAUTH_REDIRECT.substringBefore(':'))

    /* --------------------------------------------------------------- client ids */

    /**
     * Only Microsoft has one.
     *
     * Gmail signs in with an app password now, so there is no Google client id, no
     * consent screen and no Cloud project — see [Service] for why. Microsoft's id is
     * one multi-tenant registration shipped in the APK: a public client has no secret
     * to leak, and Microsoft imposes no user cap, so the same id serves everybody.
     */
    fun clientId(s: Service): String = when (s) {
        // Neither has one: Gmail signs in with an app password, and a generic IMAP server
        // is registered with nobody, so there is no client to identify.
        Service.GOOGLE, Service.IMAP -> ""
        Service.MICROSOFT -> prefs.getString("client_${s.key}", null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.MICROSOFT_CLIENT_ID
    }

    /** An app-password service needs no configuration at all. */
    fun isConfigured(s: Service): Boolean = !s.usesOAuth || clientId(s).isNotEmpty()

    /**
     * A Desktop-type client secret, present only when credentials came from
     * scripts/authorize.py. Google expects that secret to ship inside installed apps and
     * wants it back on every refresh; an Android-type client has none.
     */
    private fun clientSecret(id: String): String? =
        prefs.getString("secret_$id", null)?.takeIf { it.isNotBlank() }

    /**
     * Store a client id. Returns false if it does not look like one, rather than letting
     * the flow fail later with an opaque `invalid_client`.
     */
    suspend fun setClientId(s: Service, raw: String): Boolean {
        if (!s.usesOAuth) return false
        val cleaned = raw.trim().removePrefix("brightmailbox:")
            .substringAfter('=', raw.trim()).trim().trim('"')
        if (!UUID_RE.matches(cleaned)) return false
        if (cleaned == clientId(s)) return true
        lock.withLock {
            prefs.edit().putString("client_${s.key}", cleaned).apply()
            // A refresh token belongs to the client that issued it, so accounts on the
            // old id are dead the moment it changes. Drop them rather than leave rows
            // that will fail on the next sync with no explanation.
            accounts().filter { it.service == s }.forEach { forgetLocked(it.id) }
        }
        return true
    }

    /* ------------------------------------------------------------------ accounts */

    fun accounts(): List<Account> =
        (prefs.getStringSet(KEY_ACCOUNTS, emptySet()) ?: emptySet())
            .mapNotNull { id ->
                val svc = Service.of(prefs.getString("svc_$id", null)) ?: return@mapNotNull null
                Account(
                    id,
                    svc,
                    prefs.getString("email_$id", "") ?: "",
                    prefs.getString("name_$id", "") ?: "",
                    prefs.getString("provider_$id", "") ?: "",
                )
            }
            .sortedBy { it.email }

    /**
     * Where this account's mail lives.
     *
     * The account's own hosts when it has them, the service's constants otherwise. Every
     * connection in the app resolves through here rather than reading [Service] directly,
     * which is what lets one transport serve a provider nobody wrote code for.
     */
    fun servers(accountId: String): Servers {
        val host = prefs.getString("imaphost_$accountId", null)?.takeIf { it.isNotBlank() }
            ?: return (Service.of(prefs.getString("svc_$accountId", null)) ?: Service.GOOGLE).servers
        return Servers(
            imapHost = host,
            imapPort = prefs.getInt("imapport_$accountId", 993),
            smtpHosts = prefs.getString("smtphost_$accountId", "").orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() },
            smtpPort = prefs.getInt("smtpport_$accountId", 465),
            smtpSsl = prefs.getBoolean("smtpssl_$accountId", true),
        )
    }

    /**
     * Rename a mailbox, or clear the name by passing a blank one.
     *
     * Trimmed and capped at 24 characters because this word is drawn in a list row beside
     * a sender and a subject, and a long one would push both off the screen. Nothing else
     * validates it: it is the user's word for their own mailbox.
     */
    fun setName(id: String, name: String) {
        val clean = name.trim().take(24)
        prefs.edit().apply {
            if (clean.isEmpty()) remove("name_$id") else putString("name_$id", clean)
        }.apply()
    }

    val isSignedIn: Boolean get() = accounts().isNotEmpty()

    suspend fun forget(id: String) = lock.withLock { forgetLocked(id) }

    private fun forgetLocked(id: String) {
        val set = (prefs.getStringSet(KEY_ACCOUNTS, emptySet()) ?: emptySet()).toMutableSet()
        set.remove(id)
        prefs.edit()
            .putStringSet(KEY_ACCOUNTS, set)
            .remove("svc_$id").remove("email_$id").remove("secret_$id").remove("name_$id")
            .remove("refresh_$id").remove("access_$id").remove("expiry_$id")
            .remove("pass_$id").remove("provider_$id")
            .remove("imaphost_$id").remove("imapport_$id")
            .remove("smtphost_$id").remove("smtpport_$id").remove("smtpssl_$id")
            .apply()
        // Leave no open IMAP connection authenticated as an account we just forgot.
        Imap.disconnect(id)
    }

    /* ------------------------------------------------------------- app passwords */

    /**
     * Sign in with an app password. The credential is verified against the server before
     * it is stored, so a mistyped character is an error at the keyboard rather than a
     * sync that quietly never runs.
     *
     * Returns the account, or a sentence explaining what went wrong.
     */
    suspend fun signInWithPassword(
        service: Service,
        rawEmail: String,
        rawPassword: String,
        /** For [Service.IMAP]: where this mailbox lives. Null uses the service's own. */
        servers: Servers? = null,
        /** What to call the provider, when the service is the generic one. */
        provider: String = "",
    ): Result<Account> {
        // emailOf returns null for blank input the same as for a malformed address, so an
        // empty field used to be told it did not look like an address (light-reports#572).
        if (rawEmail.isBlank()) return Result.failure(IOException("Enter the address."))
        val email = Imap.emailOf(rawEmail)
            ?: return Result.failure(IOException("That does not look like an email address."))
        // Google prints app passwords in four groups of four. People paste them that
        // way, and the spaces are not part of the secret.
        val password = rawPassword.filterNot { it.isWhitespace() }
        if (password.isEmpty()) return Result.failure(IOException("Enter the app password."))

        val where = servers ?: service.servers
        if (!where.valid) return Result.failure(IOException("Enter the incoming server."))

        Imap.verify(where, service.usesOAuth, email, password)
            ?.let { return Result.failure(IOException(it)) }

        /*
         * The id carries the host for a generic account, not just the service key.
         *
         * `imap:alex@x.com` would collide for the same address on two different servers —
         * a work mailbox and a personal one behind the same domain is not a strange thing
         * to have. The built-in services keep their old ids untouched, so existing
         * accounts are unaffected.
         */
        val id = if (service == Service.IMAP) {
            "${service.key}:${where.imapHost}:$email"
        } else {
            service.key + ":" + email
        }
        lock.withLock {
            val set = (prefs.getStringSet(KEY_ACCOUNTS, emptySet()) ?: emptySet()).toMutableSet()
            set.add(id)
            prefs.edit().apply {
                putStringSet(KEY_ACCOUNTS, set)
                putString("svc_$id", service.key)
                putString("email_$id", email)
                putString("pass_$id", password)
                if (provider.isNotBlank()) putString("provider_$id", provider)
                if (servers != null) {
                    putString("imaphost_$id", servers.imapHost)
                    putInt("imapport_$id", servers.imapPort)
                    putString("smtphost_$id", servers.smtpHosts.joinToString(","))
                    putInt("smtpport_$id", servers.smtpPort)
                    putBoolean("smtpssl_$id", servers.smtpSsl)
                }
            }.apply()
        }
        return Result.success(Account(id, service, email, provider = provider))
    }

    /**
     * What the IMAP and SMTP layers authenticate with: an app password for Gmail, a
     * fresh OAuth access token for Outlook. Both go in the password field — XOAUTH2
     * passes the token there and encodes it itself.
     */
    suspend fun credential(accountId: String): String {
        val service = Service.of(prefs.getString("svc_$accountId", null))
            ?: throw ReauthRequired(accountId, "unknown account")
        if (!service.usesOAuth) {
            return prefs.getString("pass_$accountId", null)?.takeIf { it.isNotBlank() }
                ?: throw ReauthRequired(accountId, "no app password stored")
        }
        return token(accountId)
    }

    /* ------------------------------------------------------------- authorization */

    /** The consent URL, with a fresh PKCE verifier and state kept for the redirect. */
    fun authorizationUri(s: Service): Uri {
        val endpoint = s.authEndpoint
            ?: throw IllegalStateException("${s.key} does not use OAuth")
        val verifier = randomUrlSafe(64)
        val state = s.key + "." + randomUrlSafe(12)
        prefs.edit().putString(KEY_VERIFIER, verifier).putString(KEY_STATE, state).apply()

        return Uri.parse(endpoint).buildUpon()
            .appendQueryParameter("client_id", clientId(s))
            .appendQueryParameter("redirect_uri", redirectFor(s))
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", s.scopes.orEmpty())
            .appendQueryParameter("code_challenge", challengeOf(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .build()
    }

    /**
     * Handle the redirect. False for a user who backed out, and for a state mismatch —
     * the check that stops another app on the device feeding us its own auth code.
     */
    suspend fun onRedirect(uri: Uri): Account? {
        val expected = prefs.getString(KEY_STATE, null)
        val verifier = prefs.getString(KEY_VERIFIER, null)
        prefs.edit().remove(KEY_STATE).remove(KEY_VERIFIER).apply()

        if (expected == null || verifier == null) return null
        if (uri.getQueryParameter("state") != expected) return null
        val service = Service.of(expected.substringBefore('.')) ?: return null
        val code = uri.getQueryParameter("code")?.takeIf { it.isNotBlank() } ?: return null

        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("client_id", clientId(service))
            .add("redirect_uri", redirectFor(service))
            .add("code_verifier", verifier)
        service.scopes?.let { form.add("scope", it) }

        val body = runCatching { post(service, form.build()) }.getOrNull() ?: return null
        return store(service, body)
    }

    /** Keep the tokens from a successful sign-in. Null when the response has no refresh token. */
    private suspend fun store(service: Service, body: JSONObject): Account? {
        val refresh = body.optString("refresh_token").takeIf { it.isNotBlank() } ?: return null
        val email = emailFromIdToken(body.optString("id_token")) ?: "signed in"
        val id = service.key + ":" + email.lowercase()

        lock.withLock {
            val set = (prefs.getStringSet(KEY_ACCOUNTS, emptySet()) ?: emptySet()).toMutableSet()
            set.add(id)
            prefs.edit()
                .putStringSet(KEY_ACCOUNTS, set)
                .putString("svc_$id", service.key)
                .putString("email_$id", email)
                .putString("refresh_$id", refresh)
                .putString("access_$id", body.optString("access_token"))
                .putLong("expiry_$id", expiryFrom(body.optInt("expires_in", 0)))
                .apply()
        }
        return Account(id, service, email)
    }

    /* --------------------------------------------------------------- device code */

    /**
     * Ask for a sign-in code. See [DeviceCode] for why this exists beside the browser.
     *
     * Fails with a sentence for the screen: no client id, no network, or a registration
     * that refuses the request.
     */
    suspend fun beginDeviceCode(s: Service): Result<DeviceCode.Grant> {
        val endpoint = s.deviceEndpoint
            ?: return Result.failure(IOException("${s.label} can't sign in with a code."))
        val form = FormBody.Builder()
            .add("client_id", clientId(s))
            .add("scope", s.scopes.orEmpty())
            .build()
        val body = try {
            post(endpoint, form)
        } catch (e: TokenError) {
            return Result.failure(IOException(DeviceCode.refused(e.error)))
        } catch (e: IOException) {
            return Result.failure(IOException("Could not reach Microsoft."))
        }
        val grant = DeviceCode.grant(
            body.optString("device_code"),
            body.optString("user_code"),
            body.optString("verification_uri"),
            body.optInt("expires_in", 0),
            body.optInt("interval", 5),
        ) ?: return Result.failure(IOException("Could not get a code."))
        return Result.success(grant)
    }

    /**
     * Wait for the user to enter the code, then store the account.
     *
     * Cancellable: leaving the screen cancels the coroutine and the polling stops with it.
     * A dropped connection is not a failure — the code is still good, so keep asking
     * until it runs out.
     */
    suspend fun finishDeviceCode(s: Service, grant: DeviceCode.Grant): Result<Account> {
        var interval = grant.interval
        var elapsed = 0
        while (true) {
            delay(interval * 1000L)
            elapsed += interval
            val form = FormBody.Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("client_id", clientId(s))
                .add("device_code", grant.deviceCode)
                .build()
            val error = try {
                val body = post(s, form)
                val account = store(s, body)
                    ?: return Result.failure(IOException("Sign-in didn't complete."))
                return Result.success(account)
            } catch (e: TokenError) {
                e.error.ifBlank { "failed" }
            } catch (e: IOException) {
                ""
            }
            when (val step = DeviceCode.next(error, interval, elapsed, grant.expiresIn)) {
                is DeviceCode.Step.Wait -> interval = step.seconds
                is DeviceCode.Step.Stop -> return Result.failure(IOException(step.why))
            }
        }
    }

    /**
     * Adopt credentials obtained elsewhere — scripts/authorize.py on a computer, arriving
     * by QR. This is the path that needs no browser on the phone at all, and the fallback
     * when LightOS's browser eats the redirect.
     */
    suspend fun adopt(json: JSONObject): Account? {
        val service = Service.of(json.optString("service")) ?: return null
        val refresh = json.optString("refresh_token").trim().ifEmpty { return null }
        val id0 = json.optString("client_id").trim().ifEmpty { return null }
        val email = json.optString("email").trim().ifEmpty { "signed in" }
        val id = service.key + ":" + email.lowercase()

        lock.withLock {
            val set = (prefs.getStringSet(KEY_ACCOUNTS, emptySet()) ?: emptySet()).toMutableSet()
            set.add(id)
            prefs.edit()
                .putStringSet(KEY_ACCOUNTS, set)
                .putString("client_${service.key}", id0)
                .putString("svc_$id", service.key)
                .putString("email_$id", email)
                .putString("secret_$id", json.optString("client_secret").trim().ifEmpty { null })
                .putString("refresh_$id", refresh)
                .remove("access_$id").remove("expiry_$id")
                .apply()
        }
        return Account(id, service, email)
    }

    /* -------------------------------------------------------------------- tokens */

    /**
     * A valid access token for one account, refreshing if needed.
     *
     * invalid_grant is almost always a consent screen left in Testing, where Google
     * expires refresh tokens after seven days. Nothing is recoverable then, so drop the
     * credentials and let the UI ask for consent rather than retrying forever.
     */
    suspend fun token(accountId: String): String = lock.withLock {
        val service = Service.of(prefs.getString("svc_$accountId", null))
            ?: throw ReauthRequired(accountId, "unknown account")

        prefs.getString("access_$accountId", null)?.let { cached ->
            if (cached.isNotBlank() && System.currentTimeMillis() < prefs.getLong("expiry_$accountId", 0L)) {
                return cached
            }
        }
        val refresh = prefs.getString("refresh_$accountId", null)
            ?: throw ReauthRequired(accountId, "not signed in")

        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refresh)
            .add("client_id", clientId(service))
        clientSecret(accountId)?.let { form.add("client_secret", it) }
        service.scopes?.let { form.add("scope", it) }

        val body = try {
            post(service, form.build())
        } catch (e: TokenError) {
            if (e.error == "invalid_grant") {
                forgetLocked(accountId)
                throw ReauthRequired(accountId, "authorization expired")
            }
            throw e
        }
        val access = body.optString("access_token").takeIf { it.isNotBlank() }
            ?: throw IOException("token response carried no access_token")

        val edit = prefs.edit()
            .putString("access_$accountId", access)
            .putLong("expiry_$accountId", expiryFrom(body.optInt("expires_in", 0)))
        // Microsoft rotates refresh tokens: the response carries a new one and the old
        // one stops working. Miss this and the account dies at the next refresh.
        body.optString("refresh_token").takeIf { it.isNotBlank() }
            ?.let { edit.putString("refresh_$accountId", it) }
        edit.apply()
        access
    }

    suspend fun invalidate(accountId: String) = lock.withLock {
        prefs.edit().remove("expiry_$accountId").apply()
    }

    /* ------------------------------------------------------------------ plumbing */

    private class TokenError(val error: String, message: String) : IOException(message)

    private suspend fun post(s: Service, form: FormBody): JSONObject =
        post(s.tokenEndpoint ?: throw IOException("${s.key} does not use OAuth"), form)

    private suspend fun post(endpoint: String, form: FormBody): JSONObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(endpoint).post(form).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull() ?: JSONObject()
            if (!response.isSuccessful) {
                throw TokenError(json.optString("error"), "HTTP ${response.code}: ${text.take(200)}")
            }
            json
        }
    }

    /** A minute of slack, so a token cannot expire between the check and the request. */
    private fun expiryFrom(seconds: Int): Long =
        System.currentTimeMillis() + (seconds.coerceAtLeast(60) - 60) * 1000L

    /**
     * The email claim straight off the JWT payload. The issuer has just handed this over
     * TLS, so there is nothing to verify — it reads a claim for display, nothing more.
     * Microsoft puts it in `preferred_username` when `email` is absent.
     */
    private fun emailFromIdToken(jwt: String): String? = runCatching {
        val payload = jwt.split('.').getOrNull(1) ?: return@runCatching null
        val json = JSONObject(
            String(
                Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8,
            ),
        )
        json.optString("email").ifBlank { json.optString("preferred_username") }.ifBlank { null }
    }.getOrNull()

    private fun randomUrlSafe(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return Base64.encodeToString(buf, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun challengeOf(verifier: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(d, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private companion object {
        const val KEY_ACCOUNTS = "accounts"
        const val KEY_VERIFIER = "pkce_verifier"
        const val KEY_STATE = "auth_state"
        val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
