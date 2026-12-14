package com.flop.airdrop.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.flop.airdrop.engine.LogHub
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopProgress
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.NumberField
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * Komponen UI bersama — feedback INLINE di dalam body (bukan snackbar/toast/
 * dialog sesuai permintaan): StatusBanner, StatCard, SectionCard, MonoText.
 * v1.4: + FlopBadge, FlopProgress, FlopListRow, FlopSwitchRow, FlopHeaderBar,
 * NumberField, DebouncedNumberField (design kit untuk Settings per-item).
 */

enum class BannerKind { INFO, SUCCESS, WARN, ERROR }

/** Banner inline — pengganti total Snackbar/Toast/AlertDialog. */
@Composable
fun StatusBanner(kind: BannerKind, message: String?, modifier: Modifier = Modifier) {
    if (message.isNullOrBlank()) return
    val (container, icon) = when (kind) {
        BannerKind.INFO -> MaterialTheme.colorScheme.secondaryContainer to Icons.Filled.Info
        BannerKind.SUCCESS -> MaterialTheme.colorScheme.primaryContainer to Icons.Filled.CheckCircle
        BannerKind.WARN -> MaterialTheme.colorScheme.secondaryContainer to Icons.Filled.Warning
        BannerKind.ERROR -> MaterialTheme.colorScheme.errorContainer to Icons.Filled.Error
    }
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container),
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun StatCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    accent: Color = MaterialTheme.colorScheme.primary,
    icon: ImageVector? = null,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Icon(icon, null, tint = accent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    label.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = accent,
            )
        }
    }
}

@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
fun MonoText(
    text: String,
    maxLines: Int = 1,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    Text(
        text,
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = maxLines,
        // v1.12: overflow Ellipsis — teks panjang (alamat/tx/status) berakhir
        // "…", bukan terpotong horizontal setengah huruf.
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
fun LoadingRow(label: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Warna per tag log — padanan ANSI Node. */
@Composable
fun logTagColor(tag: LogHub.Tag): Color = when (tag) {
    LogHub.Tag.OK -> Color(0xFF22C55E)
    LogHub.Tag.FAIL, LogHub.Tag.SIGN -> Color(0xFFEF4444)
    LogHub.Tag.BUSY, LogHub.Tag.RETRY, LogHub.Tag.COOLDOWN -> Color(0xFFF59E0B)
    LogHub.Tag.NET -> Color(0xFF60A5FA)
    else -> MaterialTheme.colorScheme.onSurface
}

// =========================================================================
// DESIGN KIT v1.4 — tambahan untuk Settings per-item (15 pane) & halaman baru.
// Semua memakai gaya seragam: corner 18dp, container surfaceVariant,
// padding 16dp, spacing konsisten. Fungsi v1.3.0 dipertahankan utuh.
// =========================================================================

/** Bentuk kartu standar kit v1.4 — corner 18dp. */
val FlopCardShape = RoundedCornerShape(18.dp)

/** Badge kecil — "ok=true" hijau (primary container), "ok=false" netral. */
@Composable
fun FlopBadge(text: String, ok: Boolean, modifier: Modifier = Modifier) {
    val bg = if (ok) MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (ok) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier
            .background(bg, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/** Progress bar determinate 0..1 (nilai di luar rentang dijepit). */
@Composable
fun FlopProgress(pct: Float, modifier: Modifier = Modifier) {
    val clamped = pct.coerceIn(0f, 1f)
    LinearProgressIndicator(
        progress = { clamped },
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp),
    )
}

/**
 * Satu baris daftar generik: ikon opsional + judul + subjudul opsional +
 * slot trailing opsional; seluruh baris bisa diklik (onClick != null).
 */
@Composable
fun FlopListRow(
    leading: ImageVector?,
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val rowModifier = if (onClick != null) {
        modifier.clickable(onClick = onClick)
    } else {
        modifier
    }
    Card(
        modifier = rowModifier.fillMaxWidth(),
        shape = FlopCardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (leading != null) {
                Icon(
                    leading,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            trailing?.invoke(this)
        }
    }
}

/** Baris setting dengan Switch — judul + subjudul opsional + toggle kanan. */
@Composable
fun FlopSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = MaterialTheme.colorScheme.primary),
        )
    }
}

/**
 * Header bar standar pane: tombol kembali opsional + judul besar + subjudul
 * opsional + slot actions di kanan. Dipakai semua pane Settings v1.4.
 */
@Composable
fun FlopHeaderBar(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Kembali",
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        actions?.invoke(this)
    }
}

/**
 * NumberField v1.4 — versi publik dari NumberField privat SettingsScreen
 * v1.3.0 (komit langsung per ketikan; sinkron saat nilai eksternal berubah).
 */
@Composable
fun NumberField(label: String, value: String, onCommit: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; onCommit(it) },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * TextField angka dengan DEBOUNCE 600ms: onCommit hanya dipanggil 600ms
 * setelah ketikan terakhir (LaunchedEffect + snapshotFlow debounce), lalu
 * hanya bila isi berbeda dari nilai terakhir yang dikomit.
 *
 * v1.7.1: [decimal] true memakai KeyboardType.Decimal (field FLOP seperti
 * "Cap escrow maksimum 9.9" kini bisa diketik titik/koma — sebelumnya
 * keyboard Number membloknya sehingga nilai desimal tak bisa diedit).
 */
@OptIn(FlowPreview::class)
@Composable
fun DebouncedNumberField(
    label: String,
    value: String,
    decimal: Boolean = false,
    onCommit: (String) -> Unit,
) {
    var text by remember(value) { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(
            keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number
        ),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    LaunchedEffect(Unit) {
        var lastCommitted = text
        snapshotFlow { text }
            .debounce(600)
            .collect { t -> if (t != lastCommitted) { lastCommitted = t; onCommit(t) } }
    }
}
