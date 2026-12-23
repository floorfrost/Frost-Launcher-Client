@file:OptIn(ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.SurfaceKind
import org.polyfrost.design.ui.components.TabItem
import org.polyfrost.design.ui.components.TabRow
import org.polyfrost.design.ui.components.TabStyle
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.components.TextField
import org.polyfrost.design.ui.components.themedSurface
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.polyplus.client.frost.FrostAuthService

private enum class FrostAuthMode(val label: String) {
    SignIn("Sign in"),
    SignUp("Create account"),
}

@Composable
internal fun FrostAccountSignInCard(
    title: String = "Sign in to Frost Launcher",
    subtitle: String = "Sign in to sync your Frost friends, chat, and wardrobe.",
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    val theme = PolyTheme.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(FrostAuthMode.SignIn) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }

    val busy = FrostAuthService.busy
    val error = localError ?: FrostAuthService.authError

    fun submit() {
        if (busy) return
        val e = email.trim()
        val p = password
        val d = displayName.trim()
        if (e.isEmpty() || p.isEmpty()) {
            localError = "Enter your email and password."
            return
        }
        if (mode == FrostAuthMode.SignUp && p.length < 6) {
            localError = "Password must be at least 6 characters."
            return
        }
        localError = null
        scope.launch {
            val res = if (mode == FrostAuthMode.SignIn) {
                FrostAuthService.signIn(e, p)
            } else {
                FrostAuthService.signUp(e, p, d)
            }
            res.onFailure { localError = it.message ?: "Authentication failed." }
        }
    }

    Column(
        modifier = modifier
            .widthIn(max = 420.dp)
            .themedSurface(SurfaceKind.Card, PolyTheme.shape(16.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = theme.textColor, style = theme.typography.heading)
            Text(subtitle, color = theme.textColorSecondary, style = theme.typography.small)
        }
        TabRow(
            tabs = FrostAuthMode.entries.map { TabItem(it, it.label) },
            selected = mode,
            onSelect = {
                mode = it
                localError = null
            },
            style = TabStyle.Segmented,
            sound = null,
        )
        if (mode == FrostAuthMode.SignUp) {
            TextField(
                value = displayName,
                onValueChange = { displayName = it; localError = null },
                modifier = Modifier.fillMaxWidth(),
                placeholder = "Display name",
                size = ControlSize.Compact,
                label = "Display name",
                maxLength = 32,
                enabled = !busy,
            )
        }
        TextField(
            value = email,
            onValueChange = { email = it; localError = null },
            modifier = Modifier.fillMaxWidth(),
            placeholder = "Email",
            size = ControlSize.Compact,
            label = "Frost account email",
            maxLength = 128,
            enabled = !busy,
        )
        TextField(
            value = password,
            onValueChange = { password = it; localError = null },
            modifier = Modifier.fillMaxWidth(),
            placeholder = "Password",
            size = ControlSize.Compact,
            label = "Password",
            maxLength = 128,
            enabled = !busy,
            onSubmit = { submit() },
        )
        error?.let {
            Text(it, color = SocialDangerText, style = theme.typography.small)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                TextButton(
                    text = "Back",
                    onClick = onBack,
                    modifier = Modifier.weight(1f),
                    size = ControlSize.Large,
                )
            }
            TextButton(
                text = when {
                    busy && mode == FrostAuthMode.SignIn -> "Signing in..."
                    busy -> "Creating account..."
                    mode == FrostAuthMode.SignIn -> "Sign in"
                    else -> "Create account"
                },
                onClick = { submit() },
                modifier = Modifier.weight(1f),
                style = ControlStyle.Primary,
                enabled = !busy,
                size = ControlSize.Large,
            )
        }
    }
}

@Composable
internal fun FrostAccountBanner(
    onOpenSignIn: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val theme = PolyTheme.current
    val session = FrostAuthService.session
    Row(
        modifier = modifier
            .fillMaxWidth()
            .themedSurface(SurfaceKind.Card, PolyTheme.shape(12.dp), glass = false)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (session != null) {
            PresenceDot(online = true, size = 8.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    session.displayName,
                    color = theme.textColor,
                    style = theme.typography.body.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "Code: ${FrostAuthService.friendCode}",
                    color = theme.textColorSecondary,
                    style = theme.typography.caption,
                    maxLines = 1,
                )
            }
            TextButton(
                text = "Sign out",
                onClick = { FrostAuthService.signOut() },
                size = ControlSize.Compact,
                sound = null,
            )
        } else {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("Frost Account", color = theme.textColor, style = theme.typography.body.copy(fontWeight = FontWeight.Medium))
                Text("Sign in to sync custom capes to the cloud.", color = theme.textColorSecondary, style = theme.typography.caption)
            }
            if (onOpenSignIn != null) {
                TextButton(
                    text = "Sign in",
                    onClick = onOpenSignIn,
                    style = ControlStyle.Primary,
                    size = ControlSize.Compact,
                    sound = null,
                )
            }
        }
    }
}
