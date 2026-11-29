package com.libraryz.data.api

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The account calls match the server's contract (internal/auth/email_change.go, internal/account). */
class AccountApiTest {

    private data class Seen(val method: HttpMethod, val path: String, val body: String, val auth: String?)

    @Test
    fun changeEmailAndDeleteAreAuthenticatedWithSnakeCaseBodies() = runTest {
        val seen = mutableListOf<Seen>()
        val api = ApiClient("http://test", tokenProvider = { "access" }, engine = MockEngine { req ->
            seen += Seen(req.method, req.url.encodedPath, (req.body as? TextContent)?.text ?: "", req.headers["Authorization"])
            respond("", if (req.method == HttpMethod.Delete) HttpStatusCode.NoContent else HttpStatusCode.Accepted)
        })
        api.changeEmail("pass-phrase", "new@example.org")
        api.deleteAccount("pass-phrase")
        assertEquals(Seen(HttpMethod.Post, "/me/email", """{"current_password":"pass-phrase","new_email":"new@example.org"}""", "Bearer access"), seen[0])
        assertEquals(Seen(HttpMethod.Delete, "/me", """{"password":"pass-phrase"}""", "Bearer access"), seen[1])
    }

    @Test
    fun failuresKeepStatusAndRetryAfter() = runTest {
        val api = ApiClient("http://test", tokenProvider = { "access" }, engine = MockEngine { req ->
            if (req.method == HttpMethod.Delete) respond("current password is incorrect", HttpStatusCode.Forbidden)
            else respond("too many attempts", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "120"))
        })
        val throttled = assertFailsWith<ApiException> { api.changeEmail("p", "new@example.org") }
        assertEquals(429, throttled.status)
        assertEquals(120L, throttled.retryAfterSeconds)
        assertEquals(403, assertFailsWith<ApiException> { api.deleteAccount("wrong") }.status)
    }

    @Test
    fun exportsNameTheirFilesFromTheServer() = runTest {
        val paths = mutableListOf<String>()
        val api = ApiClient("http://test", tokenProvider = { "access" }, engine = MockEngine { req ->
            paths += req.url.encodedPath
            val csv = req.url.encodedPath.endsWith(".csv")
            respond(
                if (csv) "work_id,title\n" else "{}",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentDisposition, if (csv) "attachment; filename=\"libraryz-library-2026-11-29.csv\"" else "attachment; filename=\"libraryz-export-2026-11-29.json\""),
            )
        })
        val all = api.exportAccount()
        val lib = api.exportAccount(library = true)
        assertEquals(listOf("/me/export", "/me/export/library.csv"), paths)
        assertEquals("libraryz-export-2026-11-29.json", all.filename)
        assertEquals("libraryz-library-2026-11-29.csv", lib.filename)
        assertContentEquals("work_id,title\n".encodeToByteArray(), lib.bytes)
    }

    @Test
    fun verificationReturnsTheConfirmedAddress() = runTest {
        var body = """{"email":"new@example.org"}"""
        val api = ApiClient("http://test", engine = MockEngine { respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) })
        assertEquals("new@example.org", api.completeEmailVerification("tok"))
        body = """{"status":"ok"}"""
        assertNull(api.completeEmailVerification("tok"))
    }
}
