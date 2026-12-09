package dev.zerotermux.environment.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.facts
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.label

// How an environment is shown wherever it appears: its name, its distribution's logo and color,
// its runtime and size.

@Composable
internal fun EnvironmentMetadata(
    environment: LinuxEnvironment,
    compact: Boolean,
    modifier: Modifier = Modifier,
    /** A plugin runtime's resolved name; null falls back to the runtime kind's label. */
    runtimeName: String? = null,
) {
    // The runtime reads as a plain word first ("Virtual machine"), with its technical name beside it.
    val method = runtimeName ?: stringResource(environment.runtime.label)
    val distribution = stringResource(environment.distribution.label)
    val named = environment.customName != null && environment.customName != distribution
    val details = if (!compact && named) facts(distribution, method, environment.storage)
    else facts(method, environment.storage)
    Text(
        text = details,
        modifier = modifier,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun LinuxEnvironment.displayName(): String =
    customName ?: stringResource(distribution.label)

@Composable
internal fun DistributionIcon(distribution: Distribution, size: Dp = 40.dp) {
    val mark = when (distribution) {
        Distribution.Debian -> R.drawable.logo_debian
        Distribution.Ubuntu -> R.drawable.logo_ubuntu
        Distribution.Alpine -> R.drawable.logo_alpine
        Distribution.Kali -> R.drawable.logo_kali
        Distribution.Arch -> R.drawable.logo_arch
        Distribution.Fedora -> R.drawable.logo_fedora
        Distribution.Rocky -> R.drawable.logo_rocky
        Distribution.OpenSuse -> R.drawable.logo_opensuse
        Distribution.OpenEuler -> R.drawable.logo_openeuler
        Distribution.Void -> R.drawable.logo_void
        Distribution.Termux, Distribution.Other -> null
    }
    val accent = distribution.accent()
    Surface(
        shape = CircleShape,
        color = if (mark == null) accent.copy(alpha = 0.16f) else Color.White,
        border = if (mark == null) null else BorderStroke(size / 20, accent.copy(alpha = 0.55f)),
    ) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            if (mark != null) {
                Image(painterResource(mark), contentDescription = null, modifier = Modifier.size(size * 0.6f))
            } else {
                val icon = if (distribution == Distribution.Termux) R.drawable.ic_terminal
                else R.drawable.ic_layers
                Icon(painterResource(icon), contentDescription = null, tint = accent, modifier = Modifier.size(size * 0.55f))
            }
        }
    }
}

/** Each environment keeps its distribution's own color so people can tell environments apart at a glance. */
@Composable
internal fun Distribution.accent(): Color = when (this) {
    Distribution.Debian -> Color(0xFFC70036)
    Distribution.Ubuntu -> Color(0xFFE95420)
    Distribution.Alpine -> Color(0xFF0D7FB0)
    Distribution.Kali -> Color(0xFF367BF0)
    Distribution.Arch -> Color(0xFF1793D1)
    Distribution.Fedora -> Color(0xFF51A2DA)
    Distribution.Rocky -> Color(0xFF10B981)
    Distribution.OpenSuse -> Color(0xFF73BA25)
    Distribution.OpenEuler -> Color(0xFF002FA7)
    Distribution.Void -> Color(0xFF478061)
    Distribution.Termux, Distribution.Other -> MaterialTheme.colorScheme.primary
}
