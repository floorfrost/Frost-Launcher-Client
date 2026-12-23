@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui.wardrobe

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.IconButton
import org.polyfrost.design.ui.components.IconButtonStyle
import org.polyfrost.design.ui.components.SurfaceKind
import org.polyfrost.design.ui.components.TabItem
import org.polyfrost.design.ui.components.TabRow
import org.polyfrost.design.ui.components.TabStyle
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.components.TextField
import org.polyfrost.design.ui.components.themedSurface
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.api.TinyFdApi
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.frost.FrostCosmeticsService
import org.polyfrost.polyplus.client.utils.ClientPlatform
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

private enum class CapeSourceTab(val label: String, val icon: String) {
    File("File", "folder"),
    Url("URL", "cloud"),
}

@Composable
internal fun FrostAddCapePanel(
    onClose: () -> Unit,
    onStatus: (String) -> Unit,
    modifier: Modifier = Modifier,
    framed: Boolean = true,
) {
    val theme = PolyTheme.current
    var source by remember { mutableStateOf(CapeSourceTab.File) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<Path?>(null) }
    var picking by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val shown = remember { AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { shown.set(false) } }

    fun chooseFile() {
        if (picking) return
        picking = true
        PolyPlusClient.SCOPE.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching {
                    TinyFdApi.getInstance().openFileSelector("Choose a cape", null, arrayOf("*.png", "*.gif"), "PNG or GIF images")
                }.getOrNull()
            }
            ClientPlatform.runOnMain {
                picking = false
                if (picked != null) {
                    file = picked
                    message = null
                }
            }
        }
    }

    fun submit() {
        if (working) return
        val label = name.trim().ifEmpty { "Custom Cape" }
        val link = url.trim()
        val path = file
        val err = when (source) {
            CapeSourceTab.Url -> if (link.isEmpty()) "Enter the link to a PNG or GIF cape image." else null
            CapeSourceTab.File -> if (path == null) "Choose a PNG or GIF cape file first." else null
        }
        if (err != null) {
            message = err
            return
        }
        working = true
        message = "Adding cape..."
        PolyPlusClient.SCOPE.launch {
            val res = when (source) {
                CapeSourceTab.Url -> FrostCosmeticsService.addCapeFromUrl(label, link)
                CapeSourceTab.File -> {
                    val bytes = withContext(Dispatchers.IO) { runCatching { Files.readAllBytes(path!!) }.getOrNull() }
                    if (bytes == null) Result.failure(IllegalStateException("Could not read cape file."))
                    else FrostCosmeticsService.addCapeFromBytes(label, bytes)
                }
            }
            ClientPlatform.runOnMain {
                working = false
                res.fold(
                    onSuccess = { cape ->
                        message = null
                        onStatus("Equipped ${cape.name}.")
                        if (shown.get()) onClose()
                    },
                    onFailure = { message = it.message ?: "Failed to add cape." },
                )
            }
        }
    }

    Column(
        modifier = modifier.then(if (framed) Modifier.themedSurface(SurfaceKind.Card, PolyTheme.shape(16.dp)).padding(16.dp) else Modifier),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Add Frost cape", Modifier.weight(1f), theme.textColor, theme.typography.heading)
            IconButton("close", "Close", onClose, style = IconButtonStyle.Framed, size = ControlSize.Compact, sound = null)
        }
        TabRow(
            tabs = CapeSourceTab.entries.map { TabItem(it, it.label, it.icon) },
            selected = source,
            onSelect = {
                source = it
                message = null
            },
            style = TabStyle.Segmented,
            sound = null,
        )
        when (source) {
            CapeSourceTab.File -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Cape file", color = theme.mutedText, style = theme.typography.small)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(if (picking) "Choosing..." else "Choose file", "folder", { chooseFile() }, sound = null)
                    Text(
                        file?.fileName?.toString() ?: "No file chosen",
                        color = if (file != null) theme.textColor else theme.textColorSecondary,
                        style = theme.typography.body.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text("Supports PNG capes and animated GIF capes.", color = theme.textColorSecondary, style = theme.typography.small)
            }
            CapeSourceTab.Url -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Image URL", color = theme.mutedText, style = theme.typography.small)
                TextField(
                    value = url,
                    onValueChange = { url = it; message = null },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "https://",
                    size = ControlSize.Compact,
                    label = "Image URL",
                    maxLength = 512,
                    onSubmit = { submit() },
                )
                Text("Direct link to a PNG or animated GIF cape.", color = theme.textColorSecondary, style = theme.typography.small)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Name", color = theme.mutedText, style = theme.typography.small)
            TextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = "Custom Cape",
                size = ControlSize.Compact,
                label = "Name",
                maxLength = 40,
                onSubmit = { submit() },
            )
        }
        message?.let { Text(it, color = theme.textColorSecondary, style = theme.typography.small) }
        TextButton(
            text = if (working) "Adding..." else "Add & Equip cape",
            icon = "plus",
            onClick = { submit() },
            style = ControlStyle.Primary,
            enabled = !working,
            fillWidth = true,
            sound = null,
        )
    }
}
