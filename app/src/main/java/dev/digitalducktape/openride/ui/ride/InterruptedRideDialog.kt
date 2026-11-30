// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.ui.ride

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.digitalducktape.openride.core.ride.InterruptedRide
import dev.digitalducktape.openride.core.ride.InterruptedRides
import dev.digitalducktape.openride.core.ride.SaveInterrupted
import dev.digitalducktape.openride.ui.designsystem.component.OrAccentButton
import dev.digitalducktape.openride.ui.designsystem.component.OrConfirmDialog
import dev.digitalducktape.openride.ui.designsystem.component.OrDangerButton
import dev.digitalducktape.openride.ui.designsystem.component.OrSecondaryButton
import dev.digitalducktape.openride.ui.designsystem.OrColors
import dev.digitalducktape.openride.ui.designsystem.OrShapes
import dev.digitalducktape.openride.ui.designsystem.OrSpacing
import dev.digitalducktape.openride.ui.designsystem.OrType
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/** "18:04 recorded, started Nov 30 at 1:43 PM." plus a warning when nothing was pedalled. */
internal fun interruptedRideSummary(ride: InterruptedRide): String {
    val minutes = ride.durationSec / 60
    val seconds = ride.durationSec % 60
    val started = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
        .format(Date(ride.startEpochMs))
    val base = "%d:%02d recorded, started %s.".format(Locale.US, minutes, seconds, started)
    return if (ride.pedalled) base else "$base No pedalling was recorded."
}

/**
 * Asks what to do with the oldest interrupted ride. It always names the rider the ride belongs to, so nobody
 * finishes or throws away someone else's ride by accident. [onResumed] is called with that rider's profile id.
 */
@Composable
fun InterruptedRidePrompt(interrupted: InterruptedRides, onResumed: (profileId: Long) -> Unit) {
    val pending by interrupted.pending.collectAsState()
    val ride = pending.firstOrNull() ?: return
    val scope = rememberCoroutineScope()
    var confirmingDiscard by remember(ride.id) { mutableStateOf(false) }
    var saveFailed by remember(ride.id) { mutableStateOf(false) }

    if (confirmingDiscard) {
        OrConfirmDialog(
            title = "Discard ${ride.riderName}'s ride?",
            text = "It won't appear in their history. This can't be undone.",
            confirmText = "Discard ride",
            onConfirm = { scope.launch { interrupted.discard(ride.id) } },
            onDismiss = { confirmingDiscard = false },
        )
        return
    }

    Dialog(
        // Tapping outside is "decide later", which keeps the ride.
        onDismissRequest = { scope.launch { interrupted.decideLater(ride.id) } },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(color = OrColors.Surface, shape = OrShapes.Medium, modifier = Modifier.width(880.dp)) {
            Column(Modifier.padding(OrSpacing.lg), verticalArrangement = Arrangement.spacedBy(OrSpacing.md)) {
                Text("${ride.riderName}'s ride was interrupted", style = OrType.Title, color = OrColors.OnBackground)
                Text(interruptedRideSummary(ride), style = OrType.Body, color = OrColors.OnSurfaceMuted)
                if (saveFailed) {
                    Text("Couldn't save it yet. The ride is kept, so you can try again.",
                        style = OrType.Body, color = OrColors.OnBackground)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(OrSpacing.md)) {
                    OrSecondaryButton(text = "Decide later", onClick = { scope.launch { interrupted.decideLater(ride.id) } })
                    OrDangerButton(text = "Discard", onClick = { confirmingDiscard = true })
                    Spacer(Modifier.weight(1f))
                    val save: () -> Unit = {
                        scope.launch { saveFailed = interrupted.save(ride.id) == SaveInterrupted.FAILED }
                    }
                    if (ride.canResume) {
                        OrSecondaryButton(text = "Save", onClick = save)
                        OrAccentButton(text = "Resume ride", onClick = {
                            scope.launch { if (interrupted.resume(ride.id)) onResumed(ride.profileId) }
                        })
                    } else {
                        OrAccentButton(text = "Save to history", onClick = save)
                    }
                }
            }
        }
    }
}
