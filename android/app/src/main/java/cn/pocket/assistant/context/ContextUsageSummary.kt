package cn.pocket.assistant.context

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale

/** Input includes system/tool/protocol estimates; output and safety space are reserved separately. */
@Composable
fun ContextUsageSummary(plan: ContextBudgetPlan?, estimatedInputTokens: Int, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    if (plan == null) return
    val inputBudget = plan.inputBudget.coerceAtLeast(1)
    val used = estimatedInputTokens.coerceAtLeast(0)
    fun compact(value: Int) = if (value >= 1000) String.format(Locale.ROOT, "%.1fK", value / 1000.0) else value.toString()
    Column(modifier.then(if (onClick != null) Modifier.clickable(onClickLabel = "设置模型上下文", onClick = onClick).padding(vertical = 5.dp) else Modifier)) {
        Text("上下文 ≈${compact(used)} / ${compact(inputBudget)}${if (onClick != null) " ▾" else ""}", style = MaterialTheme.typography.labelSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (used > inputBudget || plan.blockedReason != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        LinearProgressIndicator(progress = { (used.toFloat() / inputBudget).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(2.dp))
    }
}
