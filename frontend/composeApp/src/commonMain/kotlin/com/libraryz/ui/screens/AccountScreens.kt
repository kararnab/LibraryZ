package com.libraryz.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.libraryz.data.Limits
import com.libraryz.data.User
import com.libraryz.data.api.ApiClient
import com.libraryz.data.api.describe
import com.libraryz.data.api.rethrowIfCancelled
import com.libraryz.data.capped
import com.libraryz.theme.LibraryZ
import com.libraryz.ui.components.Banner
import com.libraryz.ui.components.BannerTone
import com.libraryz.ui.components.MessageSlot
import kotlinx.coroutines.launch

/**
 * A page of Settings › Account: a top bar with the way back, and one card
 * in Settings' column (640 dp, 16 dp gutters), so the page lines up with
 * the screen it was opened from.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountPage(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to Settings")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        containerColor = MaterialTheme.colorScheme.surface,
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                    content = { Column(content = content) },
                )
            }
        }
    }
}

/** The card's heading: a serif title over a line of explanation. */
@Composable
internal fun AccountHeading(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, fontFamily = LibraryZ.tokens.serif, style = MaterialTheme.typography.headlineSmall)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The server's answer to a password-checked form, as a banner (a wrong password shows under its field). */
@Composable
internal fun AccountProblemBanner(problem: ChangePasswordProblem?) {
    MessageSlot(problem.takeUnless { it is ChangePasswordProblem.WrongCurrent }) { p ->
        when (p) {
            is ChangePasswordProblem.Throttled -> Banner(
                BannerTone.Calm,
                Icons.Rounded.HourglassTop,
                title = "Too many attempts",
                body = "For your security, try again ${retryPhrase(p.retryAfterSeconds)}. Signing in shares this limit.",
            )
            is ChangePasswordProblem.Policy -> Banner(BannerTone.Error, Icons.Rounded.Error, p.message)
            is ChangePasswordProblem.Other -> Banner(BannerTone.Error, Icons.Rounded.Error, p.message)
            ChangePasswordProblem.WrongCurrent -> Unit
        }
    }
}

@Composable
internal fun SubmitButton(
    label: String,
    busyLabel: String,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    destructive: Boolean = false,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = if (destructive) {
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            )
        } else ButtonDefaults.buttonColors(),
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.5.dp, color = LocalContentColor.current)
            Spacer(Modifier.width(10.dp))
        }
        Text(if (busy) busyLabel else label, style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * Settings › Change email. Sends a confirmation link to the new address
 * (the password checked first); the email changes once it's opened, or
 * its code entered ([onHaveCode] opens the verification screen with it).
 * [onRequested] re-reads the user so the pending address shows.
 */
@Composable
fun ChangeEmailScreen(
    api: ApiClient,
    user: User?,
    onBack: () -> Unit,
    onRequested: suspend () -> Unit,
    onHaveCode: (String) -> Unit,
    onForgotPassword: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<ChangePasswordProblem?>(null) }
    var sentTo by remember { mutableStateOf<String?>(null) }
    var enteringCode by remember { mutableStateOf(false) }
    val pending = sentTo ?: user?.pendingEmail
    val canSave = looksLikeEmail(email) && password.isNotEmpty() && !saving

    fun save() {
        if (!canSave) return
        saving = true
        problem = null
        val to = email.trim()
        scope.launch {
            try {
                api.changeEmail(password, to)
                sentTo = to
                email = ""
                password = ""
                onRequested()
            } catch (t: Throwable) {
                t.rethrowIfCancelled()
                problem = classifyChangePasswordError(t, api::describe)
            } finally {
                saving = false
            }
        }
    }

    if (enteringCode) {
        CodeDialog(
            title = "Enter your confirmation code",
            onDismiss = { enteringCode = false },
            onSubmit = { enteringCode = false; onHaveCode(it) },
        )
    }

    AccountPage("Change email", onBack, modifier) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            AccountHeading(
                "Use a different email",
                "You sign in with ${user?.email ?: "your email"}. We’ll send a link to the new address; it takes over once you open it.",
            )
            if (pending != null) {
                Column {
                    Banner(
                        BannerTone.Info,
                        Icons.Rounded.MarkEmailUnread,
                        title = "Check $pending",
                        body = "Open the link we sent to confirm it. Until then nothing changes.",
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { enteringCode = true }) { Text("Have a code?") }
                    }
                }
            }
            AccountProblemBanner(problem)
            Column {
                OutlinedTextField(
                    value = email,
                    onValueChange = {
                        email = it.capped(Limits.EMAIL)
                        if (problem is ChangePasswordProblem.Policy) problem = null
                    },
                    label = { Text(if (pending != null) "Or another address" else "New email") },
                    singleLine = true,
                    enabled = !saving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                    colors = solidFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                PasswordField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (problem == ChangePasswordProblem.WrongCurrent) problem = null
                    },
                    label = "Current password",
                    shown = showPassword,
                    onToggleShown = { showPassword = !showPassword },
                    enabled = !saving,
                    isError = problem == ChangePasswordProblem.WrongCurrent,
                    supportingText = if (problem == ChangePasswordProblem.WrongCurrent) {
                        { Text("That’s not your current password.") }
                    } else null,
                    imeAction = ImeAction.Done,
                    onDone = ::save,
                )
                TextButton(
                    onClick = onForgotPassword,
                    enabled = !saving,
                    modifier = Modifier.align(Alignment.End),
                ) { Text("Forgot your password?") }
            }
            SubmitButton("Send confirmation link", "Sending…", saving, canSave, ::save)
        }
    }
}

/**
 * Settings › Delete account. Says what goes and what stays, offers the
 * data download first ([onExport]), and deletes once the password checks
 * out; [onDeleted] signs this device out.
 */
@Composable
fun DeleteAccountScreen(
    api: ApiClient,
    user: User?,
    onBack: () -> Unit,
    onExport: (() -> Unit)?,
    onDeleted: () -> Unit,
    onForgotPassword: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<ChangePasswordProblem?>(null) }
    val canDelete = password.isNotEmpty() && !deleting

    fun delete() {
        if (!canDelete) return
        deleting = true
        problem = null
        scope.launch {
            try {
                api.deleteAccount(password)
                onDeleted()
            } catch (t: Throwable) {
                t.rethrowIfCancelled()
                problem = classifyChangePasswordError(t, api::describe)
                deleting = false
            }
        }
    }

    AccountPage("Delete account", onBack, modifier) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            AccountHeading(
                "Delete your account?",
                "This can’t be undone. You’ll be signed out on every device, and ${user?.email ?: "your email"} can only sign up again as a new account.",
            )
            DeletionSummary()
            if (onExport != null) {
                Banner(
                    BannerTone.Plain,
                    Icons.Rounded.Download,
                    title = "Want a copy first?",
                    body = "Download your library, notes and the rest before they’re gone.",
                    action = { TextButton(onClick = onExport, enabled = !deleting) { Text("Download") } },
                )
            }
            AccountProblemBanner(problem)
            Column {
                PasswordField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (problem == ChangePasswordProblem.WrongCurrent) problem = null
                    },
                    label = "Password",
                    shown = showPassword,
                    onToggleShown = { showPassword = !showPassword },
                    enabled = !deleting,
                    isError = problem == ChangePasswordProblem.WrongCurrent,
                    supportingText = if (problem == ChangePasswordProblem.WrongCurrent) {
                        { Text("That’s not your password.") }
                    } else null,
                    imeAction = ImeAction.Done,
                    onDone = {},
                )
                TextButton(
                    onClick = onForgotPassword,
                    enabled = !deleting,
                    modifier = Modifier.align(Alignment.End),
                ) { Text("Forgot your password?") }
            }
            SubmitButton("Delete my account", "Deleting…", deleting, canDelete, ::delete, destructive = true)
        }
    }
}

/** What deleting removes and what stays (internal/account.Service.Delete). */
@Composable
private fun DeletionSummary() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SummaryGroup(
            "Deleted",
            listOf(
                "Your library: shelves, reading progress, ratings and notes",
                "Edit suggestions still waiting for review, or turned down",
                "Your sign-in on every device, and your email address",
            ),
        )
        SummaryGroup(
            "Kept, without your name",
            listOf("Books you uploaded and edits that were approved: other readers rely on them"),
        )
    }
}

@Composable
private fun SummaryGroup(title: String, items: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        items.forEach {
            // The bullet in its own column, so wrapped lines hang under the text.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("•", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Enough to send: one "@" with text on both sides and a dot after it (the server checks properly). */
internal fun looksLikeEmail(s: String): Boolean {
    val t = s.trim()
    val at = t.indexOf('@')
    return at > 0 && at == t.lastIndexOf('@') && t.indexOf('.', at) > at + 1 && !t.endsWith('.') && t.none { it.isWhitespace() }
}

/** Solid fields on the tinted card, so they read as places to type. */
@Composable
internal fun solidFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
    errorContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
)

@Composable
internal fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    shown: Boolean,
    onToggleShown: () -> Unit,
    enabled: Boolean,
    isError: Boolean,
    supportingText: (@Composable () -> Unit)?,
    imeAction: ImeAction,
    onDone: () -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        isError = isError,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        trailingIcon = {
            IconButton(onClick = onToggleShown) {
                Icon(
                    if (shown) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (shown) "Hide password" else "Show password",
                )
            }
        },
        supportingText = supportingText,
        colors = solidFieldColors(),
        modifier = Modifier.fillMaxWidth(),
    )
}
