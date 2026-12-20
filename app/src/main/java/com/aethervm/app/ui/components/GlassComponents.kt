package com.aethervm.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.aethervm.app.core.model.ExecutionTier
import com.aethervm.app.ui.theme.AetherColors

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = if (elevated) AetherColors.GlassSurfaceElevated else AetherColors.GlassSurface,
        border = BorderStroke(1.dp, AetherColors.GlassBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            content = content
        )
    }
}

@Composable
fun TierBadge(
    tier: ExecutionTier,
    modifier: Modifier = Modifier
) {
    val accent = when (tier) {
        ExecutionTier.AVF -> AetherColors.AccentEmerald
        ExecutionTier.ROOT_KVM -> AetherColors.AccentEmerald
        ExecutionTier.QEMU_MTTCG -> AetherColors.AccentCyan
        ExecutionTier.QEMU_X86_LEGACY -> AetherColors.AccentAmber
        ExecutionTier.NATIVE_PROOT -> AetherColors.AccentViolet
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(accent)
            )
            Text(
                text = tier.badge,
                style = MaterialTheme.typography.labelMedium,
                color = accent
            )
        }
    }
}

@Composable
fun MetricPill(
    label: String,
    value: String,
    accent: Color = AetherColors.TextPrimary,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFFFFFFFF).copy(alpha = 0.04f),
        border = BorderStroke(1.dp, AetherColors.GlassBorder)
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = AetherColors.TextMuted
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                color = accent
            )
        }
    }
}
