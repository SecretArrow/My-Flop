package com.flop.airdrop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.logTagColor
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.BannerKind

/** Logs: viewer log live (ring buffer 2000 baris) dengan warna tag. */
@Composable
fun LogsScreen() {
    val logs by LogHub.logs.collectAsState()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            StatusBanner(
                if (logs.isEmpty()) BannerKind.INFO else BannerKind.SUCCESS,
                if (logs.isEmpty()) "Belum ada log." else "${logs.size} baris (ring buffer 2000)"
            )
        }
        items(logs.asReversed(), key = { it.time.toString() + it.message.hashCode() }) { e ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(6.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                MonoText("[${e.timeText}] ", modifier = Modifier.width(70.dp))
                MonoText(
                    "[${e.tag.name}] ",
                    color = logTagColor(e.tag),
                    modifier = Modifier.width(80.dp),
                )
                MonoText(e.message, maxLines = 3, modifier = Modifier.weight(1f))
            }
        }
    }
}
