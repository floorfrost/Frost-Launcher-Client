@file:OptIn(ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui.lobbysocial

import androidx.compose.foundation.layout.height
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import net.minecraft.client.resources.language.I18n
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.polyplus.client.frost.FrostAuthService
import org.polyfrost.polyplus.client.gui.FrostAccountSignInCard
import org.polyfrost.polyplus.client.gui.SocialToastHost
import org.polyfrost.polyplus.client.gui.lobbyshell.ConsentStep
import org.polyfrost.polyplus.client.gui.lobbyshell.ConsentWidth
import org.polyfrost.polyplus.client.gui.lobbyshell.LobbyLayout
import org.polyfrost.polyplus.client.gui.lobbyshell.PageScrim
import org.polyfrost.polyplus.client.gui.lobbyshell.centerColumn
import org.polyfrost.polyplus.privacy.PrivacyConsent
import org.polyfrost.design.ui.components.EmptyState
import org.polyfrost.design.ui.components.LoadState
import org.polyfrost.design.ui.components.ToastDefaults

internal enum class SocialAvailability { Ready, Connecting, SignedOut, Declined }

private const val POLL_MILLIS = 300L

private fun liveAvailability(): SocialAvailability = when {
    !PrivacyConsent.allowsOnlineServices() -> SocialAvailability.Declined
    FrostAuthService.initializing -> SocialAvailability.Connecting
    FrostAuthService.isSignedIn -> SocialAvailability.Ready
    else -> SocialAvailability.SignedOut
}

@Composable
internal fun rememberAvailability(): SocialAvailability {
    val availability by produceState(liveAvailability()) {
        while (true) {
            value = liveAvailability()
            delay(POLL_MILLIS)
        }
    }
    return availability
}

@Composable
internal fun rememberSignInPaused(): Boolean = false

@Composable
internal fun rememberSocialPageState(): SocialPageState {
    val source = remember { LiveSocialSource() }
    val state = remember(source) { SocialPageState(source) }
    LaunchedEffect(source) { source.refresh() }
    DisposableEffect(Unit) { onDispose { state.dialog = null } }
    return state
}

@Composable
internal fun SocialDialogHost(state: SocialPageState) {
    state.dialog?.let { dialog -> state.source.Dialog(dialog) { state.dialog = null } }
}

@Composable
internal fun SocialPage(onBack: () -> Unit) {
    val state = rememberSocialPageState()
    val availability = rememberAvailability()
    Box(Modifier.fillMaxSize()) {
        PageScrim()
        if (availability == SocialAvailability.Ready) {
            SocialDirectory(state, state.source.snapshot(), onBack)
        } else {
            BlockedMessage(availability, state.source, onBack, centerColumn())
        }
        SocialToastHost(Modifier.padding(top = LobbyLayout.Top - ToastDefaults.margin, end = LobbyLayout.Margin - ToastDefaults.margin), alignment = Alignment.TopEnd)
        SocialDialogHost(state)
    }
}

@Composable
internal fun BlockedMessage(availability: SocialAvailability, source: SocialSource, onBack: () -> Unit, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        when (availability) {
            SocialAvailability.Declined -> ConsentStep("Friends, messages and hosted worlds need online services.", Modifier.width(ConsentWidth), onBack) { }
            SocialAvailability.SignedOut -> FrostAccountSignInCard(
                title = "Frost Social",
                subtitle = "Sign in with your Frost Launcher account to view friends, chat, and invites.",
                onBack = onBack,
            )
            else -> EmptyState("Connecting", Modifier.width(ConsentWidth).socialSurface(), state = LoadState.Loading)
        }
    }
}
