package io.zerotermux.next.environment.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.common.ChoiceRow
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.ChrootNgSupport
import io.zerotermux.next.environment.ROOTFS_RUNTIMES
import io.zerotermux.next.environment.RuntimeKind
import io.zerotermux.next.environment.allows

/**
 * Picks the runtime of a rootfs environment, when creating it and when editing it. Each option opens
 * with "No root needed" on a line of its own, since both names read like tools that need root, then
 * says what it trades. chroot-ng carries an "Experimental" tag. A runtime that can't run here, on
 * this device or for this environment's package, stays listed but dimmed with the reason in that
 * first line.
 */
@Composable
internal fun RuntimeChoice(
    selected: RuntimeKind,
    onSelect: (RuntimeKind) -> Unit,
    chrootNgSupport: ChrootNgSupport,
    /** Runtimes the environment's package declared; null allows all of them. */
    declared: Set<RuntimeKind>?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            // List rows carry their own 16 dp inset. Reaching 16 dp past the column on each side puts
            // the radio buttons in line with the heading and the name field above them.
            .layout { measurable, constraints ->
                val bleed = 16.dp.roundToPx()
                val wide = constraints.copy(
                    minWidth = constraints.minWidth + bleed * 2,
                    maxWidth = constraints.maxWidth + bleed * 2,
                )
                val placeable = measurable.measure(wide)
                layout(placeable.width - bleed * 2, placeable.height) { placeable.place(-bleed, 0) }
            }
            .selectableGroup(),
    ) {
        ROOTFS_RUNTIMES.forEach { runtime ->
            val deviceUnsupported = runtime == RuntimeKind.ChrootNg && chrootNgSupport == ChrootNgSupport.DeviceUnsupported
            val environmentUnsupported = !declared.allows(runtime) ||
                (runtime == RuntimeKind.ChrootNg && chrootNgSupport == ChrootNgSupport.EnvironmentUnsupported)
            val available = !deviceUnsupported && !environmentUnsupported
            val root = when {
                available -> R.string.runtime_no_root
                deviceUnsupported -> R.string.runtime_no_root_device_unsupported
                else -> R.string.runtime_no_root_environment_unsupported
            }
            ChoiceRow(
                label = runtime.shortLabel,
                selected = runtime == selected,
                onClick = { onSelect(runtime) },
                supporting = stringResource(root) + "\n" + stringResource(runtime.description),
                tag = if (runtime == RuntimeKind.ChrootNg) stringResource(R.string.runtime_experimental) else null,
                enabled = available,
            )
        }
    }
}

private val RuntimeKind.description: Int
    get() = when (this) {
        RuntimeKind.PRoot -> R.string.runtime_proot_body
        RuntimeKind.ChrootNg -> R.string.runtime_chroot_ng_body
        RuntimeKind.Avf, RuntimeKind.Termux -> error("$this is not a rootfs runtime")
    }
