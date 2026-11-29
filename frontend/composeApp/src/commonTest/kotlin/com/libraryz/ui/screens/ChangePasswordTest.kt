package com.libraryz.ui.screens

import com.libraryz.data.api.ApiException
import kotlin.test.Test
import kotlin.test.assertEquals

class ChangePasswordTest {
    private val describe: (Throwable) -> String = { "described" }

    @Test
    fun statusesMapToTheirProblems() {
        assertEquals(ChangePasswordProblem.WrongCurrent, classifyChangePasswordError(ApiException(403, "current password is incorrect", "x"), describe))
        assertEquals(
            ChangePasswordProblem.Policy("Password must be at least 8 characters"),
            classifyChangePasswordError(ApiException(400, "password must be at least 8 characters", "x"), describe),
        )
        assertEquals(
            ChangePasswordProblem.Policy("Email already registered"),
            classifyChangePasswordError(ApiException(409, "email already registered", "x"), describe),
        )
        assertEquals(ChangePasswordProblem.Throttled(120), classifyChangePasswordError(ApiException(429, "", "x", retryAfterSeconds = 120), describe))
        assertEquals(ChangePasswordProblem.Other("described"), classifyChangePasswordError(ApiException(503, "", "x"), describe))
        assertEquals(ChangePasswordProblem.Other("described"), classifyChangePasswordError(RuntimeException("io"), describe))
    }

    @Test
    fun retryPhraseRoundsUpToMinutes() {
        assertEquals("in a few minutes", retryPhrase(null))
        assertEquals("in 1 second", retryPhrase(1))
        assertEquals("in 40 seconds", retryPhrase(40))
        assertEquals("in 1 minute", retryPhrase(60))
        assertEquals("in 2 minutes", retryPhrase(61))
        assertEquals("in 15 minutes", retryPhrase(900))
    }

    @Test
    fun emailsWorthSending() {
        for (ok in listOf("a@b.co", " reader@example.org ", "first.last@sub.example.com")) assertEquals(true, looksLikeEmail(ok), ok)
        for (bad in listOf("", "a", "a@b", "@b.co", "a@@b.co", "a@b.", "a b@c.co", "a@.co")) assertEquals(false, looksLikeEmail(bad), bad)
    }

    @Test
    fun deletedContributorsAreNamedSo() {
        fun c(id: Long, name: String?) = com.libraryz.data.Contribution(
            id = "c", workId = "w", contributorId = id, status = "approved",
            createdAt = "2026-11-29T00:00:00Z", updatedAt = "2026-11-29T00:00:00Z", contributorName = name,
        )
        assertEquals("Deleted account", contributorLabel(c(0, null)))
        assertEquals("User #7", contributorLabel(c(7, "")))
        assertEquals("Ann", contributorLabel(c(7, "Ann")))
    }
}
