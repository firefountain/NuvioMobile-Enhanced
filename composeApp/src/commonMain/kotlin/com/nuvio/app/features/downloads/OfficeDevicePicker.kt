package com.nuvio.app.features.downloads

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_fork_office_pick_cancel
import nuvio.composeapp.generated.resources.downloads_fork_office_pick_send
import nuvio.composeapp.generated.resources.downloads_fork_office_pick_this_device
import nuvio.composeapp.generated.resources.downloads_fork_office_pick_title
import nuvio.composeapp.generated.resources.downloads_fork_office_pick_unreachable
import org.jetbrains.compose.resources.stringResource

/**
 * Fork (firefountain): "Where do you want it offline?" — this profile's devices registered with
 * OFFICE. This device is pre-selected. [onSend] receives the chosen device ids.
 */
@Composable
internal fun OfficeDevicePickerDialog(
    onDismiss: () -> Unit,
    onSend: (List<String>) -> Unit,
) {
    val thisDevice = remember { OfficeRelay.thisDeviceId() }
    var devices by remember { mutableStateOf<List<OfficeDevice>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(setOf(thisDevice)) }

    LaunchedEffect(Unit) {
        OfficeRelay.devices()
            .onSuccess { list ->
                // This device first, then the rest by name.
                devices = list.sortedWith(compareBy<OfficeDevice> { it.id != thisDevice }.thenBy { it.name.lowercase() })
            }
            .onFailure { error = it.message }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.downloads_fork_office_pick_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when {
                    error != null -> Text(stringResource(Res.string.downloads_fork_office_pick_unreachable, error.orEmpty()))
                    devices == null -> CircularProgressIndicator(modifier = Modifier.padding(8.dp))
                    else -> devices.orEmpty().forEach { device ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selected = if (device.id in selected) selected - device.id else selected + device.id
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = device.id in selected, onCheckedChange = null)
                            Text(
                                text = if (device.id == thisDevice) {
                                    stringResource(Res.string.downloads_fork_office_pick_this_device, device.name)
                                } else {
                                    device.name
                                },
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSend(selected.toList()) },
                enabled = error == null && devices != null && selected.isNotEmpty(),
            ) { Text(stringResource(Res.string.downloads_fork_office_pick_send)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.downloads_fork_office_pick_cancel)) }
        },
    )
}
