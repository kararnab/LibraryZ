package com.libraryz.data.api

import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.HttpSend
import com.libraryz.data.Contribution
import com.libraryz.data.Edition
import com.libraryz.data.Limits
import com.libraryz.data.Recommendation
import com.libraryz.data.User
import com.libraryz.data.UploadQuota
import com.libraryz.data.UserBook
import com.libraryz.data.Work
import com.libraryz.data.capped
import com.libraryz.data.telemetry.CrashBatch
import com.libraryz.data.telemetry.EventBatch
import kotlinx.serialization.json.JsonElement
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.providers.BearerTokens
import io.ktor.client.plugins.auth.providers.RefreshTokensParams
import io.ktor.client.plugins.auth.providers.bearer
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.forms.formData
import io.ktor.client.plugins.onUpload
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

@Serializable
data class SignUpRequest(val email: String, val password: String, val name: String)

@Serializable
data class LoginRequest(val email: String, val password: String)

@Serializable
data class PasswordResetRequest(val email: String)

@Serializable
data class CompletePasswordResetRequest(val token: String, val newPassword: String)

@Serializable
data class TokenRequest(val token: String)

@Serializable
data class ChangePasswordRequest(val currentPassword: String, val newPassword: String)

@Serializable
data class ChangeEmailRequest(val currentPassword: String, val newEmail: String)

@Serializable
data class DeleteAccountRequest(val password: String)

@Serializable
data class VerifiedEmail(val email: String = "")

@Serializable
data class CreateWorkRequest(
    val title: String,
    val authors: String? = null,
    val description: String? = null,
    val language: String? = null,
    val publicationYear: Int? = null,
    val isbn: String? = null,
    val openlibraryId: String? = null,
)

@Serializable
data class RemovalRequest(
    val reason: String,
    // Content (the default, left off the wire) keeps the file blocked; Technical lets it be uploaded again.
    val kind: RemovalKind = RemovalKind.Content,
)

/** Why a moderator takes something down; see the server's RemovalKind. */
@Serializable
enum class RemovalKind {
    /** Rights, spam, abuse: the same file can't be uploaded again. */
    @SerialName("content") Content,

    /** A broken or unreadable file: the same file may be uploaded again. */
    @SerialName("technical") Technical,
}

@Serializable
data class SubmitContributionRequest(val patch: Map<String, JsonElement>)

// Partial patch for PUT /me/library/{work_id}. Null fields are dropped on the
// wire (Json.encodeDefaults stays false), so each call sends only what it
// means to change — set status without clobbering an existing rating, etc.
@Serializable
data class UpsertLibraryRequest(
    val status: String? = null,
    val shelf: String? = null,
    val currentPage: Int? = null,
    val totalPages: Int? = null,
    val progressPercent: Int? = null,
    val rating: Int? = null,
    val notes: String? = null,
    /** When each group changed; [LibraryState] fills these in. */
    val stamps: LibraryStamps? = null,
    /** The notes stamp the edit started from (conflicts keep both texts). */
    val notesBase: String? = null,
    /** Clears [UserBook.notesOther]: the reader chose. */
    val resolveNotes: Boolean? = null,
)

/** Per-group stamps of an [UpsertLibraryRequest]. */
@Serializable
data class LibraryStamps(
    val status: String? = null,
    val progress: String? = null,
    val rating: String? = null,
    val shelf: String? = null,
    val notes: String? = null,
)

/** [token] is the short-lived access token; [refreshToken] renews it. */
data class Session(val token: String, val refreshToken: String? = null)

@Serializable
data class RefreshRequest(val refreshToken: String)

@Serializable
data class TokenPairResponse(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String = "Bearer",
    val expiresIn: Int = 0,
)

/**
 * How [ApiClient] keeps a session alive. Implemented by [AuthState]:
 * - [refreshToken] is presented to `/auth/refresh` when a call gets a 401
 *   (Ktor's `Auth` plugin, `bearer { refreshTokens }`);
 * - [onRefreshed] persists the rotated pair;
 * - [onSessionExpired] is called when the session can't be renewed (refresh
 *   token rejected), so the app can clear it and send the user to sign in.
 */
interface SessionHooks {
    val refreshToken: String?
    suspend fun onRefreshed(session: Session)
    suspend fun onSessionExpired()
}

/**
 * Endpoints that must never carry a (possibly stale) access token. The
 * credential ones take credentials in the body: sending one to
 * `/auth/refresh` would also let the bearer provider try to "refresh" a
 * failed refresh. Telemetry is never tied to an account.
 */
private val anonymousAuthPaths = listOf(
    "/auth/login", "/auth/signup", "/auth/refresh", "/auth/logout",
    "/auth/password-reset", "/auth/password-reset/complete", "/auth/email-verification/complete",
    "/telemetry/crashes", "/telemetry/events",
)

/** [filename] is null when the server didn't name the file. */
/** [sha256] is the server's `X-Content-SHA256`: what [bytes] must hash to. */
class DownloadedFile(val filename: String?, val bytes: ByteArray, val sha256: String? = null)

/**
 * Extracts the filename from a `Content-Disposition` header, preferring the
 * RFC 8187 `filename*=UTF-8''…` form (non-ASCII titles) over the ASCII
 * `filename="…"` fallback. Returns null if neither is present.
 */
internal fun parseContentDispositionFilename(header: String): String? {
    Regex("""filename\*\s*=\s*UTF-8''([^;\s]+)""", RegexOption.IGNORE_CASE)
        .find(header)?.groupValues?.get(1)
        ?.let(::percentDecodeUtf8)
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }
    return Regex("""filename\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
        .find(header)?.groupValues?.get(1)
        ?.takeIf { it.isNotBlank() }
}

private fun percentDecodeUtf8(s: String): String? {
    val out = ArrayList<Byte>(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '%') {
            if (i + 2 >= s.length) return null
            out += s.substring(i + 1, i + 3).toIntOrNull(16)?.toByte() ?: return null
            i += 3
        } else {
            out += c.code.toByte()
            i++
        }
    }
    return out.toByteArray().decodeToString()
}

class ApiException(
    val status: Int,
    val body: String,
    message: String,
    /** The `Retry-After` seconds on a 429, when the server sent one. */
    val retryAfterSeconds: Long? = null,
) : RuntimeException("$message [HTTP $status]: $body") {
    /**
     * What to show the user. 4xx bodies from the backend are deliberately
     * user-facing validation messages (e.g. "invalid patch: title must not
     * be empty"), so surface them verbatim; 5xx bodies are generic and the
     * full [message] is more useful for a bug report.
     */
    val userMessage: String
        get() = body.trim().takeIf { status in 400..499 && it.isNotEmpty() } ?: (message ?: "Request failed")
}

// 409 body from POST /works/{id}/editions when the file is already stored as
// an edition (on this work or another one).
@Serializable
internal data class DuplicateEditionBody(
    val editionId: String? = null,
    val workId: String? = null,
    val error: String? = null,
)

/**
 * The uploaded file is already in the library as [editionId] on [workId].
 * The message is user-facing — UploadSheet shows it verbatim.
 */
class DuplicateEditionException(
    val editionId: String?,
    val workId: String?,
    message: String = "This file is already in the library.",
) : RuntimeException(message)

/**
 * Tiny HTTP client wrapping the LibraryZ backend. Engine is auto-selected
 * from whichever ktor-client-<engine> dep is on the source set's classpath.
 *
 * Auth is Ktor's `Auth` plugin with a `bearer` provider: [tokenProvider]
 * supplies the access token, attached to every request except the
 * credential endpoints ([anonymousAuthPaths]); on a 401 the plugin calls
 * [renew], which rotates the pair via `/auth/refresh` and retries once.
 * Public endpoints accept the token too (an expired one is simply ignored
 * server-side), so there's no per-call opt-in.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
class ApiClient(
    // Settings can point the app at another server; takes effect on the next request.
    var baseUrl: String,
    private val tokenProvider: () -> String? = { null },
    engine: HttpClientEngine? = null,
    private val sessionHooks: SessionHooks? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        namingStrategy = JsonNamingStrategy.SnakeCase
    }

    private val client: HttpClient = (if (engine != null) {
        HttpClient(engine) { configure() }
    } else {
        HttpClient { configure() }
    }).also { c ->
        // Every request says whether the server is there: no answer at all
        // means offline, any answer (even an error status) means back.
        c.plugin(HttpSend).intercept { request ->
            try {
                execute(request).also { reachable = true }
            } catch (e: Throwable) {
                if (isUnreachable(e)) reachable = false
                throw e
            }
        }
    }

    /**
     * False once a request got no answer from the server; true again after
     * any answer. Compose state, so the app's offline strip and the actions
     * that need a connection follow it.
     */
    var reachable: Boolean by mutableStateOf(true)
        private set

    /** Asks the server whether it's there (`GET /health`), updating [reachable]. */
    suspend fun ping(): Boolean = catchingNonCancel { client.get("$baseUrl/health").status.isSuccess() }.getOrDefault(false)

    private fun HttpClientConfig<*>.configure() {
        expectSuccess = false
        install(ContentNegotiation) { json(this@ApiClient.json) }
        install(Logging) { level = LogLevel.INFO }
        install(Auth) {
            bearer {
                // AuthState is the source of truth (sign-in, sign-out and
                // refreshes all go through it), so read it on every request
                // rather than letting the plugin cache a stale pair.
                cacheTokens = false
                loadTokens { tokenProvider()?.let { BearerTokens(it, sessionHooks?.refreshToken) } }
                sendWithoutRequest { req -> anonymousAuthPaths.none { req.url.encodedPath.endsWith(it) } }
                refreshTokens { renew() }
            }
        }
        defaultRequest {
            contentType(ContentType.Application.Json)
        }
    }

    // Refresh tokens are single-use and the backend revokes the whole session
    // if one is presented twice, so concurrent 401s must share one refresh.
    private val refreshLock = Mutex()

    /**
     * The bearer provider's `refreshTokens`: rotates the pair via
     * `/auth/refresh`. Returns the new tokens (the plugin retries the request
     * with them) or null (the 401 goes back to the caller).
     *
     * - Another request already refreshed while we waited: reuse its tokens.
     * - Refresh rejected (401/400): the session is gone — report it via
     *   [SessionHooks.onSessionExpired] so the app signs the user out.
     * - Transient failure (offline, 429, 5xx): keep the session.
     */
    private suspend fun RefreshTokensParams.renew(): BearerTokens? {
        val hooks = sessionHooks ?: return null
        return refreshLock.withLock {
            val current = tokenProvider() ?: return@withLock null
            if (current != oldTokens?.accessToken) {
                return@withLock BearerTokens(current, hooks.refreshToken)
            }
            val refresh = hooks.refreshToken ?: run {
                hooks.onSessionExpired()
                return@withLock null
            }
            val resp = try {
                client.post("$baseUrl/auth/refresh") {
                    markAsRefreshTokenRequest()
                    setBody(RefreshRequest(refresh))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return@withLock null
            }
            when {
                resp.status.isSuccess() -> {
                    val pair: TokenPairResponse = resp.body()
                    hooks.onRefreshed(Session(pair.accessToken, pair.refreshToken))
                    BearerTokens(pair.accessToken, pair.refreshToken)
                }
                resp.status == HttpStatusCode.TooManyRequests || resp.status.value >= 500 -> null
                else -> {
                    hooks.onSessionExpired()
                    null
                }
            }
        }
    }

    // ----- Telemetry (consented; see Telemetry) -----

    /** Sends crash reports; returns the HTTP status (202 when taken). */
    suspend fun sendCrashes(batch: CrashBatch): Int =
        client.post("$baseUrl/telemetry/crashes") { setBody(batch) }.status.value

    /** Sends usage events; returns the HTTP status (202 when taken). */
    suspend fun sendEvents(batch: EventBatch): Int =
        client.post("$baseUrl/telemetry/events") { setBody(batch) }.status.value

    // ----- Auth -----

    /** Creates the account and signs in: the server returns a token pair. */
    suspend fun signUp(req: SignUpRequest): Session {
        val resp = client.post("$baseUrl/auth/signup") { setBody(req) }
        if (resp.status != HttpStatusCode.Created) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "signup failed")
        }
        return resp.toSession("signup")
    }

    /** Authenticated. Reads live DB state for `is_moderator`. */
    suspend fun me(): User {
        val resp = client.get("$baseUrl/auth/me")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "me failed")
        }
        return resp.body()
    }

    suspend fun login(req: LoginRequest): Session {
        val resp = client.post("$baseUrl/auth/login") { setBody(req) }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "login failed")
        }
        return resp.toSession("login")
    }

    private suspend fun HttpResponse.toSession(what: String): Session {
        val pair = runCatching { body<TokenPairResponse>() }.getOrNull()
        if (pair == null || pair.accessToken.isBlank() || pair.refreshToken.isBlank()) {
            throw ApiException(status.value, bodyAsText(), "$what response has no token pair")
        }
        return Session(pair.accessToken, pair.refreshToken)
    }

    /** Ends the session [refreshToken] belongs to. Best-effort; never throws for HTTP errors. */
    suspend fun logout(refreshToken: String) {
        client.post("$baseUrl/auth/logout") { setBody(RefreshRequest(refreshToken)) }
    }

    /** Authenticated. Ends every session of the current user on every device. */
    suspend fun logoutAll() {
        val resp = client.post("$baseUrl/auth/logout-all")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "logout everywhere failed")
        }
    }

    /**
     * Authenticated. Sets a new password after checking [current]. This
     * session stays signed in; the account's other sessions end. 403 = wrong
     * current password (deliberately not 401, which would trigger a token
     * refresh), 400 = new password rejected by policy, 429 = throttled (the
     * sign-in budget, so it carries Retry-After).
     */
    suspend fun changePassword(current: String, new: String) {
        val resp = client.post("$baseUrl/me/password") { setBody(ChangePasswordRequest(current, new)) }
        if (!resp.status.isSuccess()) {
            throw ApiException(
                resp.status.value, resp.bodyAsText(), "password change failed",
                retryAfterSeconds = resp.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
            )
        }
    }

    /**
     * Authenticated. Emails a confirmation link to [newEmail] after checking
     * [currentPassword]; nothing changes until it's followed (or its code
     * entered: [completeEmailVerification]). `/auth/me` shows the address
     * as `pending_email` meanwhile. 403 = wrong password, 409 = the address
     * has an account, 400 = invalid or unchanged, 429 = throttled (the
     * sign-in budget, or the confirmation email's cooldown).
     */
    suspend fun changeEmail(currentPassword: String, newEmail: String) {
        val resp = client.post("$baseUrl/me/email") { setBody(ChangeEmailRequest(currentPassword, newEmail)) }
        if (!resp.status.isSuccess()) {
            throw ApiException(
                resp.status.value, resp.bodyAsText(), "email change failed",
                retryAfterSeconds = resp.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
            )
        }
    }

    /**
     * Authenticated. Deletes the account after checking [password]. Every
     * session ends, this one included: the caller signs out locally after.
     * 403 = wrong password, 429 = throttled.
     */
    suspend fun deleteAccount(password: String) {
        val resp = client.delete("$baseUrl/me") { setBody(DeleteAccountRequest(password)) }
        if (!resp.status.isSuccess()) {
            throw ApiException(
                resp.status.value, resp.bodyAsText(), "account deletion failed",
                retryAfterSeconds = resp.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
            )
        }
    }

    /**
     * Authenticated. Everything the server keeps about the account as JSON
     * ([library] = false), or the library as CSV ([library] = true), named
     * as the server chose.
     */
    suspend fun exportAccount(library: Boolean = false): DownloadedFile {
        val resp = client.get("$baseUrl/me/export" + if (library) "/library.csv" else "")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "export failed")
        }
        return DownloadedFile(
            filename = resp.headers[HttpHeaders.ContentDisposition]?.let(::parseContentDispositionFilename),
            bytes = resp.body(),
        )
    }

    // ----- Password reset & email verification -----
    //
    // Client side of a contract the backend implements on top of iam's
    // Recovery (StartPasswordReset / CompletePasswordReset /
    // StartEmailVerification / CompleteEmailVerification). iam issues the
    // single-use tokens; the server emails them as links. Status codes:
    //   2xx success · 400 password rejected by policy (body is user-facing)
    //   410 token unknown, used or expired · 429 throttled

    /**
     * Anonymous. Asks for a reset link for [email]. The server answers the
     * same whether or not the account exists, so this can't reveal which
     * emails are registered.
     */
    suspend fun requestPasswordReset(email: String) {
        val resp = client.post("$baseUrl/auth/password-reset") { setBody(PasswordResetRequest(email)) }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "password reset request failed")
        }
    }

    /** Anonymous. Sets a new password with the emailed [token]; signs out every session. */
    suspend fun completePasswordReset(token: String, newPassword: String) {
        val resp = client.post("$baseUrl/auth/password-reset/complete") {
            setBody(CompletePasswordResetRequest(token, newPassword))
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "password reset failed")
        }
    }

    /** Authenticated. Emails the current user a verification link. */
    suspend fun requestEmailVerification() {
        val resp = client.post("$baseUrl/me/email-verification")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "email verification request failed")
        }
    }

    /**
     * Anonymous. Confirms the address the emailed [token] was sent to: the
     * account's own, or the new one of an email change (which then takes
     * over). Returns the confirmed address when the server says it.
     * 409 = an email change to an address that got an account meanwhile.
     */
    suspend fun completeEmailVerification(token: String): String? {
        val resp = client.post("$baseUrl/auth/email-verification/complete") { setBody(TokenRequest(token)) }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "email verification failed")
        }
        return catchingNonCancel { resp.body<VerifiedEmail>().email }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    // ----- Catalog -----

    suspend fun listWorks(limit: Int = 50, offset: Int = 0): List<Work> {
        val resp = client.get("$baseUrl/works") {
            parameter("limit", limit)
            parameter("offset", offset)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "list works failed")
        }
        return resp.body()
    }

    /** Public. Free-text search over title / authors / description. */
    suspend fun searchWorks(q: String, limit: Int = 50, offset: Int = 0): List<Work> {
        val resp = client.get("$baseUrl/works/search") {
            parameter("q", q.capped(Limits.QUERY))
            parameter("limit", limit)
            parameter("offset", offset)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "search works failed")
        }
        return resp.body()
    }

    suspend fun getWork(id: String): Work {
        val resp = client.get("$baseUrl/works/$id")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "get work failed")
        }
        return resp.body()
    }

    /** Public. Lists contributions, optionally filtered by status. */
    suspend fun listContributions(
        status: String? = "pending",
        limit: Int = 50,
        offset: Int = 0,
    ): List<Contribution> {
        val resp = client.get("$baseUrl/contributions") {
            if (status != null) parameter("status", status)
            parameter("limit", limit)
            parameter("offset", offset)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "list contributions failed")
        }
        return resp.body()
    }

    /** Moderator-only. Approves a pending contribution and applies its patch. */
    suspend fun approveContribution(id: String): Contribution {
        val resp = client.post("$baseUrl/contributions/$id/approve")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "approve failed")
        }
        return resp.body()
    }

    /** Moderator-only. Rejects a pending contribution without applying it. */
    suspend fun rejectContribution(id: String): Contribution {
        val resp = client.post("$baseUrl/contributions/$id/reject")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "reject failed")
        }
        return resp.body()
    }

    /** Authenticated. Submits a proposed edit (flat partial patch) for a work. */
    suspend fun submitContribution(workId: String, patch: Map<String, JsonElement>): Contribution {
        val resp = client.post("$baseUrl/works/$workId/contributions") {
            setBody(SubmitContributionRequest(patch))
        }
        if (resp.status != HttpStatusCode.Created) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "submit contribution failed")
        }
        return resp.body()
    }

    /**
     * Removes a work and its editions (soft delete). Moderators can remove any
     * work; anyone else only a work they created that has no editions.
     */
    suspend fun deleteWork(id: String, removal: RemovalRequest) {
        val resp = client.delete("$baseUrl/works/$id") {
            setBody(removal)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "remove work failed")
        }
    }

    /** Moderator-only. Takes a single edition down (soft delete). */
    suspend fun deleteEdition(id: String, removal: RemovalRequest) {
        val resp = client.delete("$baseUrl/editions/$id") {
            setBody(removal)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "remove edition failed")
        }
    }

    /** Authenticated. Creates a new Work (no file attached). */
    suspend fun createWork(req: CreateWorkRequest): Work {
        val resp = client.post("$baseUrl/works") {
            setBody(req)
        }
        if (resp.status != HttpStatusCode.Created) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "create work failed")
        }
        return resp.body()
    }

    // ----- Personal library (all authenticated) -----

    /** Lists the caller's library entries, optionally filtered. */
    suspend fun listLibrary(status: String? = null, shelf: String? = null): List<UserBook> {
        val resp = client.get("$baseUrl/me/library") {
            if (status != null) parameter("status", status)
            if (shelf != null) parameter("shelf", shelf)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "list library failed")
        }
        return resp.body()
    }

    /**
     * Returns the caller's entry for [workId], or null if they haven't added
     * the work yet. A 404 is the expected "not in library" signal, not an
     * error, so it maps to null rather than throwing.
     */
    suspend fun getLibraryEntry(workId: String): UserBook? {
        val resp = client.get("$baseUrl/me/library/$workId")
        if (resp.status == HttpStatusCode.NotFound) return null
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "get library entry failed")
        }
        return resp.body()
    }

    /** Creates or updates the caller's entry for [workId] (partial patch). */
    suspend fun upsertLibraryEntry(workId: String, req: UpsertLibraryRequest): UserBook {
        val resp = client.put("$baseUrl/me/library/$workId") {
            setBody(req)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "upsert library entry failed")
        }
        return resp.body()
    }

    /**
     * Removes the work from the caller's library, as of [stamp] (null = now).
     * Not there any more counts as done. Returns the entry if the server
     * kept it (changed elsewhere after [stamp]), else null.
     */
    suspend fun removeFromLibrary(workId: String, stamp: String? = null): UserBook? {
        val resp = client.delete("$baseUrl/me/library/$workId") {
            if (stamp != null) parameter("stamp", stamp)
        }
        if (!resp.status.isSuccess() && resp.status != HttpStatusCode.NotFound) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "remove from library failed")
        }
        // 200: kept, because it changed elsewhere after the removal was made.
        return if (resp.status == HttpStatusCode.OK) resp.body() else null
    }

    /** Authenticated. Personalized recommendations (MF model + fallback). */
    suspend fun recommendations(limit: Int = 20): List<Recommendation> {
        val resp = client.get("$baseUrl/me/recommendations") {
            parameter("limit", limit)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "recommendations failed")
        }
        return resp.body()
    }

    /** Authenticated. Hides a work from future recommendations. */
    suspend fun dismissRecommendation(workId: String) {
        val resp = client.post("$baseUrl/me/recommendations/$workId/dismiss")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "dismiss recommendation failed")
        }
    }

    /** Authenticated. Undoes [dismissRecommendation]; a no-op if it wasn't dismissed. */
    suspend fun undismissRecommendation(workId: String) {
        val resp = client.delete("$baseUrl/me/recommendations/$workId/dismiss")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "undo dismiss failed")
        }
    }

    /**
     * Authenticated. The caller's upload allowance, and whether a file of
     * [size] bytes fits in it right now.
     */
    suspend fun uploadQuota(size: Long = 0): UploadQuota {
        val resp = client.get("$baseUrl/me/upload-quota") {
            parameter("size", size)
        }
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "upload quota failed")
        }
        return resp.body()
    }

    /** Public. Returns the raw edition bytes. */
    suspend fun downloadEdition(id: String): ByteArray = downloadEditionFile(id).bytes

    /**
     * Public. Returns the edition bytes plus the filename the server chose
     * (from `Content-Disposition`; "<Title> - <Authors>.<format>"), so every
     * platform names saved files the same way.
     */
    suspend fun downloadEditionFile(id: String): DownloadedFile {
        val resp = client.get("$baseUrl/editions/$id/download")
        if (!resp.status.isSuccess()) {
            throw ApiException(resp.status.value, resp.bodyAsText(), "download edition failed")
        }
        return DownloadedFile(
            filename = resp.headers[HttpHeaders.ContentDisposition]?.let(::parseContentDispositionFilename),
            bytes = resp.body(),
            sha256 = resp.headers["X-Content-SHA256"],
        )
    }

    /**
     * Authenticated. Uploads the bytes as a new Edition of [workId].
     * Multipart parts: `format`, optional `language`, `file` (with filename).
     * Backend dedupes on sha256 — re-uploading identical bytes returns the
     * existing Edition.
     */
    suspend fun uploadEdition(
        workId: String,
        format: String,
        language: String?,
        fileName: String,
        bytes: ByteArray,
        // Fraction of the request body sent, 0..1. Reaching 1 means the
        // server now has the file and is checking it.
        onProgress: ((Float) -> Unit)? = null,
    ): Edition {
        val resp = client.submitFormWithBinaryData(
            url = "$baseUrl/works/$workId/editions",
            formData = formData {
                append("format", format)
                if (!language.isNullOrBlank()) append("language", language)
                append(
                    key = "file",
                    value = bytes,
                    headers = Headers.build {
                        append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
                    },
                )
            },
        ) {
            if (onProgress != null) {
                onUpload { sent, total ->
                    if (total != null && total > 0) onProgress((sent.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
        if (resp.status == HttpStatusCode.Conflict) {
            val dup = runCatching {
                json.decodeFromString(DuplicateEditionBody.serializer(), resp.bodyAsText())
            }.getOrNull()
            // No edition to point at means the match was taken down by a
            // moderator; the server's message explains that.
            val removedMessage = dup?.error?.takeIf { dup.editionId == null }
                ?.replaceFirstChar { it.uppercase() }?.let { "$it." }
            if (removedMessage != null) throw DuplicateEditionException(null, null, removedMessage)
            throw DuplicateEditionException(dup?.editionId, dup?.workId)
        }
        if (resp.status != HttpStatusCode.Created) {
            throw ApiException(
                resp.status.value, resp.bodyAsText(), "upload edition failed",
                retryAfterSeconds = resp.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
            )
        }
        return resp.body()
    }

    fun close() { client.close() }
}
