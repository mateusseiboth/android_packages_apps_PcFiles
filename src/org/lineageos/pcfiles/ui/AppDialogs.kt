package org.lineageos.pcfiles.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.lineageos.pcfiles.FilesViewModel
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.ProviderRoot
import org.lineageos.pcui.scroll.desktopScroll

/** The apps' roots hidden from the sidebar; a click shows one again. */
@Composable
fun HiddenAppsDialog(vm: FilesViewModel) {
    val roots by vm.services.apps.roots.collectAsState()
    val hidden by vm.services.apps.hidden.collectAsState()
    val items = roots.filter { it.key in hidden }
    DialogFrame(
        icon = Icons.Filled.Apps,
        onDismissRequest = { vm.dialog = null },
        title = { Text(stringResource(R.string.dialog_hidden_apps)) },
        text = {
            Column {
                Text(stringResource(R.string.dialog_hidden_apps_text), style = MaterialTheme.typography.bodyMedium)
                val list = rememberLazyListState()
                LazyColumn(Modifier.heightIn(max = 420.dp).padding(top = 8.dp).desktopScroll(list), state = list) {
                    items(items, key = { it.key }) { root -> HiddenAppRow(vm, root) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.dialog = null }) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun HiddenAppRow(vm: FilesViewModel, root: ProviderRoot) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { vm.showAppRoot(root) }.padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppRootIcon(vm, root, 32.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(root.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            root.summary.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The root's own icon (the provider's, else its app's); the apps glyph until it is loaded. */
@Composable
fun AppRootIcon(vm: FilesViewModel, root: ProviderRoot, size: Dp, accent: Accent = Accent.NEUTRAL) {
    val icons by vm.services.apps.icons.collectAsState()
    val icon = icons[root.key] ?: return IconTile(Icons.Filled.Apps, accent, size = size)
    Image(icon.asImageBitmap(), contentDescription = null, modifier = Modifier.size(size))
}
