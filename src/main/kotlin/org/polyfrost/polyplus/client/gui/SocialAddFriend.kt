@file:OptIn(ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.DialogButtonLayout
import org.polyfrost.design.ui.components.DialogTitle
import org.polyfrost.design.ui.components.ModalDialog
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.components.TextField
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.polyplus.client.frost.FrostAuthService
import org.polyfrost.polyplus.client.frost.FrostSocialService
import org.polyfrost.polyplus.client.gui.events.CouponCode
import org.polyfrost.polyplus.client.network.http.responses.ReferralInfo
import org.polyfrost.polyplus.client.social.FriendsRepository
import org.polyfrost.polyplus.client.social.SocialErrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.OffsetDateTime

@Composable
internal fun AddFriendDialog(onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val myCode = FrostAuthService.friendCode

    fun submit() {
        val name = query.trim()
        if (name.isEmpty() || sending) return
        sending = true
        error = null
        scope.launch {
            val found = withContext(Dispatchers.IO) { FrostSocialService.findUser(name) }
                .getOrElse {
                    error = "Couldn't look up that Frost player"
                    sending = false
                    return@launch
                }
            if (found == null) {
                error = "No Frost player found matching \"$name\""
                sending = false
                return@launch
            }
            withContext(Dispatchers.IO) { FrostSocialService.sendRequest(found.uid) }
                .onSuccess {
                    FriendsRepository.refreshAll()
                    SocialNotices.emit("Friend request sent to ${found.displayName}")
                    sending = false
                    onDismiss()
                }
                .onFailure {
                    SocialErrors.emit("Couldn't send friend request", it)
                    sending = false
                }
        }
    }

    ModalDialog(
        onDismiss = onDismiss,
        width = 400.dp,
        title = { DialogTitle("Add Frost friend") },
        buttonLayout = DialogButtonLayout.Fill,
        buttons = {
            TextButton(text = "Cancel", icon = SOCIAL_ASSETS + "x-close.svg", onClick = onDismiss, modifier = Modifier.weight(1f), size = ControlSize.Large)
            TextButton(
                text = if (sending) "Sending…" else "Send request",
                icon = SOCIAL_ASSETS + "user-plus-01.svg",
                onClick = { submit() },
                modifier = Modifier.weight(1f),
                style = ControlStyle.Primary,
                enabled = query.isNotBlank() && !sending,
                size = ControlSize.Large,
            )
        },
    ) {
        Text("Enter a friend's Friend Code, Display Name, Email, or Minecraft username", color = SocialTextSecondary, style = PolyTheme.current.typography.label.copy(fontWeight = FontWeight.Normal))
        TextField(
            value = query,
            onValueChange = { query = it; error = null },
            size = ControlSize.Large,
            placeholder = "Friend code, name, or email",
            leadingIcon = SOCIAL_ASSETS + "search-lg.svg",
            maxLength = 64,
            fontSize = 14.sp,
            onSubmit = { submit() },
        )
        error?.let { Text(it, color = SocialDangerText, style = PolyTheme.current.typography.small) }
        if (myCode.isNotEmpty()) {
            Text("Your Frost Friend Code", color = SocialTextSecondary, style = PolyTheme.current.typography.small)
            CouponCode(myCode)
            Text(
                "Give this code to a friend using Frost Launcher so they can add you right away.",
                color = SocialTextSecondary,
                style = PolyTheme.current.typography.small,
            )
        }
    }
}

internal val REFERRAL_CODE = Regex("[A-HJ-NP-Z2-9]{8}")

internal fun looksLikeReferralCode(name: String): Boolean =
    REFERRAL_CODE.matches(name) || (name.any(Char::isDigit) && REFERRAL_CODE.matches(name.uppercase()))

internal fun ReferralInfo.canRedeem(now: Instant = Instant.now()): Boolean =
    referredBy == null && redeemableUntil?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }?.isAfter(now) == true
