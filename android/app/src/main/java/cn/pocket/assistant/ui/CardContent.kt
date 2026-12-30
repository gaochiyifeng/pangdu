package cn.pocket.assistant.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.cards.ActionKind
import cn.pocket.assistant.cards.Card
import cn.pocket.assistant.cards.CardAction
import cn.pocket.assistant.cards.CardParser

/**
 * Renders a structured result card (T09-01). Button taps are reported through [onAction] so the
 * host screen decides how to send a follow-up; open_uri is validated again here before launching.
 */
@Composable
fun CardContent(
    card: Card,
    modifier: Modifier = Modifier,
    onAction: (CardAction) -> Unit = {},
    /** Called when a MARK action is tapped, with the action value (e.g. a pickup code). */
    onMark: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val markedRows = remember(card) { mutableStateListOf<String>() }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(card.title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            if (card.subtitle.isNotBlank()) {
                Text(card.subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            when (card.type) {
                cn.pocket.assistant.cards.CardType.COMPARE -> {
                    if (card.rows.isNotEmpty()) CompareTable(card, markedRows) { action, rowKey ->
                        handleAction(action, rowKey, markedRows, context, onAction, onMark)
                    }
                    if (card.items.isNotEmpty()) ItemList(card.copy(rows = emptyList()), markedRows) { action, rowKey ->
                        handleAction(action, rowKey, markedRows, context, onAction, onMark)
                    }
                }
                cn.pocket.assistant.cards.CardType.LEDGER -> LedgerView(card)
                else -> ItemList(card, markedRows) { action, rowKey ->
                    handleAction(action, rowKey, markedRows, context, onAction, onMark)
                }
            }

            if (card.actions.isNotEmpty()) {
                ActionRow(card.actions) { handleAction(it, "card", markedRows, context, onAction, onMark) }
            }
            if (card.footnote.isNotBlank()) {
                Text(card.footnote, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun CompareTable(card: Card, marked: List<String>, onAction: (CardAction, String) -> Unit) {
    // Keep the platform and total visible while long quote details wrap on a phone.
    if (card.columns == listOf("平台", "应付(元)", "核对结果和报价明细") && card.rows.all { it.cells.size == 3 }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            card.rows.forEachIndexed { index, row ->
                val key = "row:$index"
                var expanded by remember(card, index) { mutableStateOf(false) }
                val details = row.cells[2]
                val accent = if (row.highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(row.cells[0], Modifier.weight(1f), fontWeight = FontWeight.Medium)
                            Text(if (row.cells[1] == "—") "待核对" else "¥" + row.cells[1],
                                color = accent, style = MaterialTheme.typography.titleMedium)
                        }
                        Text(details.substringBefore('\n'), style = MaterialTheme.typography.bodySmall, color = accent)
                        if (details.contains('\n')) {
                            if (expanded) Text(details.substringAfter('\n'), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起明细" else "查看明细") }
                        }
                        if (row.actions.isNotEmpty() && key !in marked) ActionRow(row.actions) { onAction(it, key) }
                    }
                }
            }
        }
        return
    }
    val scroll = rememberScrollState()
    Column(Modifier.horizontalScroll(scroll)) {
        if (card.columns.isNotEmpty()) {
            Row(Modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
                card.columns.forEach { Text(it, Modifier.widthIn(min = 76.dp).padding(6.dp), fontWeight = FontWeight.Bold, fontSize = 12.sp) }
            }
        }
        card.rows.forEachIndexed { index, row ->
            val key = "row:$index"
            val bg = if (row.highlight) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent
            Column(Modifier.background(bg)) {
                Row {
                    row.cells.forEach { cell ->
                        Text(cell, Modifier.widthIn(min = 76.dp).padding(6.dp),
                            fontWeight = if (row.highlight) FontWeight.Bold else FontWeight.Normal, fontSize = 12.sp)
                    }
                }
                if (row.actions.isNotEmpty() && key !in marked) ActionRow(row.actions) { onAction(it, key) }
            }
        }
    }
}

@Composable
private fun ItemList(card: Card, marked: List<String>, onAction: (CardAction, String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        card.items.forEachIndexed { index, item ->
            val key = "item:$index"
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    if (item.subtitle.isNotBlank()) Text(item.subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (item.badge.isNotBlank()) Text(item.badge, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
            if (item.actions.isNotEmpty() && key !in marked) ActionRow(item.actions) { onAction(it, key) }
        }
        card.rows.forEachIndexed { index, row ->
            val key = "row:${card.items.size + index}"
            Row(Modifier.fillMaxWidth()) {
                row.cells.forEach { Text(it, Modifier.weight(1f).padding(4.dp), fontSize = 12.sp) }
            }
            if (row.actions.isNotEmpty() && key !in marked) ActionRow(row.actions) { onAction(it, key) }
        }
    }
}

@Composable
private fun LedgerView(card: Card) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        card.rows.forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.cells.forEach { Text(it, Modifier.weight(1f).padding(4.dp), fontSize = 12.sp,
                    fontWeight = if (row.highlight) FontWeight.Bold else FontWeight.Normal) }
            }
        }
        card.items.forEach { Text("${it.title} ${it.badge}", fontSize = 12.sp) }
    }
}

@Composable
private fun ActionRow(actions: List<CardAction>, onClick: (CardAction) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
        actions.forEach { action ->
            val text = when (action.kind) {
                ActionKind.OPEN_URI -> "↗ ${action.label}"
                ActionKind.AGENT, ActionKind.REPLY -> "➤ ${action.label}"
                ActionKind.REMIND -> "⏰ ${action.label}"
                ActionKind.MARK -> "✓ ${action.label}"
            }
            AssistChip(onClick = { onClick(action) }, label = { Text(text, fontSize = 11.sp) })
        }
    }
}

private fun handleAction(
    action: CardAction,
    rowKey: String,
    marked: MutableList<String>,
    context: android.content.Context,
    onAction: (CardAction) -> Unit,
    onMark: (String) -> Unit
) {
    when (action.kind) {
        ActionKind.MARK -> {
            marked.add(rowKey)
            onMark(action.value)
        }
        ActionKind.OPEN_URI -> {
            // Defense in depth: re-validate scheme at tap time, never trust stored card blindly.
            if (CardParser.isAllowedUri(action.value)) {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(action.value)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
        ActionKind.AGENT, ActionKind.REPLY, ActionKind.REMIND -> onAction(action)
    }
}
