package com.buenotty.blockfy.feature_whatsnew

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import com.buenotty.blockfy.R

/**
 * Shows what changed since the version the user last opened. A fresh install has nothing to catch up on,
 * so it is marked as seen without a dialog.
 */
@Composable
fun WhatsNewHost(lastSeen: Int, freshInstall: Boolean, onSeen: (Int) -> Unit) {
    val context = LocalContext.current
    val current = PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0)).toInt()
    val unseen = if (lastSeen == 0 && freshInstall) emptyList() else Changelog.unseen(lastSeen, current)
    LaunchedEffect(lastSeen, current, unseen.isEmpty()) {
        if (unseen.isEmpty() && lastSeen < current) onSeen(current)
    }
    if (unseen.isEmpty()) return
    AlertDialog(
        onDismissRequest = { onSeen(current) },
        title = { Text(stringResource(R.string.whatsnew_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                unseen.forEach { release ->
                    Text(release.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                    release.notes.forEach { Text("• " + stringResource(it), style = MaterialTheme.typography.bodyMedium) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSeen(current) }) { Text(stringResource(R.string.whatsnew_ok)) } }
    )
}
