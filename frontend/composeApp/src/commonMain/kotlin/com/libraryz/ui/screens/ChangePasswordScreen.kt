package com.libraryz.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.libraryz.data.api.ApiClient
import com.libraryz.data.api.ApiException
import com.libraryz.data.api.describe
import com.libraryz.data.api.rethrowIfCancelled
import com.libraryz.ui.components.Banner
import com.libraryz.ui.components.BannerTone
import kotlinx.coroutines.launch

/**
 * What went wrong with a password-checked change (password, email, account
 * deletion), from the server's contract (internal/auth/password_change.go,
 * reauth.go).
 */
internal sealed interface ChangePasswordProblem {
    /** 403: the current password didn't match. Shown under that field. */
    data object WrongCurrent : ChangePasswordProblem
    /** 400: the new password was refused; [message] is the server's. */
    data class Policy(val message: String) : ChangePasswordProblem
    /** 429: the sign-in budget ran out. */
    data class Throttled(val retryAfterSeconds: Long?) : ChangePasswordProblem
    /** Anything else, already worded for the reader. */
    data class Other(val message: String) : ChangePasswordProblem
}

internal fun classifyChangePasswordError(e: Throwable, describe: (Throwable) -> String): ChangePasswordProblem = when {
    e is ApiException && e.status == 403 -> ChangePasswordProblem.WrongCurrent
    // 409: an email change to an address that has an account.
    e is ApiException && (e.status == 400 || e.status == 409) -> ChangePasswordProblem.Policy(e.userMessage.replaceFirstChar { it.uppercase() })
    e is ApiException && e.status == 429 -> ChangePasswordProblem.Throttled(e.retryAfterSeconds)
    else -> ChangePasswordProblem.Other(describe(e))
}

/** "in 3 minutes" / "in 40 seconds" / "in a few minutes". */
internal fun retryPhrase(seconds: Long?): String = when {
    seconds == null || seconds <= 0 -> "in a few minutes"
    seconds < 60 -> if (seconds == 1L) "in 1 second" else "in $seconds seconds"
    else -> ((seconds + 59) / 60).let { if (it == 1L) "in 1 minute" else "in $it minutes" }
}

/**
 * Settings › Change password. Checks the current password, keeps this
 * device signed in and signs the others out; [onChanged] goes back and
 * says so. [onForgotPassword] opens the reset-email flow for whoever can't
 * remember the current one.
 */
@Composable
fun ChangePasswordScreen(
    api: ApiClient,
    onBack: () -> Unit,
    onChanged: () -> Unit,
    onForgotPassword: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var showCurrent by remember { mutableStateOf(false) }
    var showNext by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<ChangePasswordProblem?>(null) }
    val canSave = current.isNotEmpty() && next.length >= MIN_PASSWORD && !saving

    fun save() {
        if (!canSave) return
        saving = true
        problem = null
        scope.launch {
            try {
                api.changePassword(current, next)
                onChanged()
            } catch (t: Throwable) {
                t.rethrowIfCancelled()
                problem = classifyChangePasswordError(t, api::describe)
            } finally {
                saving = false
            }
        }
    }

    AccountPage("Change password", onBack, modifier) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            AccountHeading("Choose a new password", "Enter your current password, then the new one.")
            AccountProblemBanner(problem)
            Column {
                PasswordField(
                    value = current,
                    onValueChange = {
                        current = it
                        if (problem == ChangePasswordProblem.WrongCurrent) problem = null
                    },
                    label = "Current password",
                    shown = showCurrent,
                    onToggleShown = { showCurrent = !showCurrent },
                    enabled = !saving,
                    isError = problem == ChangePasswordProblem.WrongCurrent,
                    supportingText = if (problem == ChangePasswordProblem.WrongCurrent) {
                        { Text("That’s not your current password.") }
                    } else null,
                    imeAction = ImeAction.Next,
                    onDone = {},
                )
                TextButton(
                    onClick = onForgotPassword,
                    enabled = !saving,
                    modifier = Modifier.align(Alignment.End),
                ) { Text("Forgot your current password?") }
                // Same group as the link: the link's own tap
                // padding is the gap, not that plus the card's.
                PasswordField(
                    value = next,
                    onValueChange = {
                        next = it
                        if (problem is ChangePasswordProblem.Policy) problem = null
                    },
                    label = "New password",
                    shown = showNext,
                    onToggleShown = { showNext = !showNext },
                    enabled = !saving,
                    isError = false,
                    supportingText = { PasswordHint(next.length) },
                    imeAction = ImeAction.Done,
                    onDone = ::save,
                )
            }
            Banner(
                BannerTone.Plain,
                Icons.Outlined.Lock,
                "You’ll stay signed in here. Your other devices will be signed out.",
            )
            SubmitButton("Update password", "Updating…", saving, canSave, ::save)
        }
    }
}
