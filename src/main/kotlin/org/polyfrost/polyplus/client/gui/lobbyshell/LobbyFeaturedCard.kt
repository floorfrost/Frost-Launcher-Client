@file:OptIn(ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui.lobbyshell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.IconButton
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.components.TooltipPlacement
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.polyplus.client.PolyPlusConfig
import org.polyfrost.polyplus.client.gui.MainMenuReplacement
import org.polyfrost.polyplus.client.gui.SOCIAL_ASSETS

private val CardActionHeight = 40.dp
private val OfferActionLabel = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium)
private val CardGutter = 12.dp

@Composable
internal fun LobbyCornerCard(modifier: Modifier) {
    var offered by remember { mutableStateOf(!PolyPlusConfig.vanillaOfferDismissed) }
    if (offered) {
        VanillaOfferCard(modifier) {
            MainMenuReplacement.dismissVanillaOffer()
            offered = false
        }
    }
}

@Composable
private fun VanillaOfferCard(modifier: Modifier, onDismiss: () -> Unit) {
    Box(modifier.width(LobbyLayout.UnitWidth).panel()) {
        Column(Modifier.fillMaxWidth().padding(CardGutter), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().height(28.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Prefer vanilla Minecraft?", Modifier.weight(1f), style = PolyTheme.current.typography.body.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false)
                IconButton(icon = SOCIAL_ASSETS + "x-close.svg", contentDescription = "Dismiss", onClick = onDismiss, modifier = Modifier.size(28.dp), tooltipPlacement = TooltipPlacement.BelowStart)
            }
            Text("Switch to the Frost Classic main menu with Minecraft's own pause screen and startup. To return, press the Frost Launcher logo in the top right of that menu.", color = PolyTheme.current.mutedText, style = PolyTheme.current.typography.small)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(text = "Keep Lobby", onClick = onDismiss, modifier = Modifier.weight(1f).height(CardActionHeight), style = ControlStyle.Tinted, shape = PolyTheme.shape(12.dp), size = ControlSize.Large, fillWidth = true, labelStyle = OfferActionLabel, glass = false)
                TextButton(text = "Use vanilla Minecraft", onClick = MainMenuReplacement::useVanillaOffer, modifier = Modifier.weight(1f).height(CardActionHeight), style = ControlStyle.Tinted, shape = PolyTheme.shape(12.dp), size = ControlSize.Large, fillWidth = true, labelStyle = OfferActionLabel, glass = false)
            }
        }
    }
}
