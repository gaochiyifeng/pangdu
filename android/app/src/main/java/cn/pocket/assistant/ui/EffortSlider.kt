package cn.pocket.assistant.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.core.ReasoningOption
import cn.pocket.assistant.pet.PetPreferences
import kotlin.math.roundToInt

/**
 * Maps reasoning effort index (0 until count) to animation tier 1..5.
 * If count <= 1, returns 3.
 */
fun effortAnimation(index: Int, count: Int): Int {
    if (count <= 1) return 3
    val clamped = index.coerceIn(0, count - 1)
    val mapped = (clamped * 4.0 / (count - 1.0)).roundToInt() + 1
    return mapped.coerceIn(1, 5)
}

fun effortActionDescription(characterId: String, tier: Int): String =
    if (characterId == "dog") {
        when (tier) {
            1 -> "1档 · 悠闲慢走"
            2 -> "2档 · 轻快小跑"
            3 -> "3档 · 卖力奔跑"
            4 -> "4档 · 全速冲刺"
            else -> "5档 · 穿铠甲全功率冲刺！"
        }
    } else {
        when (tier) {
            1 -> "1档 · 从容品茶"
            2 -> "2档 · 翻书思索"
            3 -> "3档 · 快步推演"
            4 -> "4档 · 抬手施法"
            else -> "5档 · 紫玫瑰魔法全开！"
        }
    }

@Composable
fun EffortSlider(
    options: List<ReasoningOption>,
    selectedId: String,
    onSelect: (String) -> Unit,
    reduceMotion: Boolean = false,
    characterId: String? = null,
    modifier: Modifier = Modifier
) {
    if (options.isEmpty()) {
        Text("这个模型不支持调推理强度", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }

    if (reduceMotion || options.size == 1) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { item ->
                Row(
                    Modifier.fillMaxWidth().clickable { onSelect(item.id) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selectedId == item.id, { onSelect(item.id) })
                    Column(Modifier.padding(start = 4.dp)) {
                        Text(item.label, fontSize = 13.sp)
                        if (item.source.isNotBlank()) {
                            Text(item.source, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        return
    }

    val context = LocalContext.current
    val resolvedChar = characterId ?: remember { runCatching { PetPreferences(context).characterId }.getOrDefault("sister") }
    val selectedIndex = options.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    var sliderPosition by remember(selectedId, options) { mutableFloatStateOf(selectedIndex.toFloat()) }
    val currentIdx = sliderPosition.roundToInt().coerceIn(0, options.lastIndex)
    val currentOption = options.getOrNull(currentIdx)
    val tier = effortAnimation(currentIdx, options.size)

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // T04-04: Character action card reacting to effort tier 1..5
        Surface(
            color = if (tier == 5) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Image(
                    painter = painterResource(PetPreferences.avatarResId(resolvedChar)),
                    contentDescription = null,
                    modifier = Modifier
                        .size(44.dp)
                        .scale(0.9f + tier * 0.04f)
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        effortActionDescription(resolvedChar, tier),
                        fontSize = 12.sp,
                        fontWeight = if (tier == 5) FontWeight.Bold else FontWeight.Medium,
                        color = if (tier == 5) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        currentOption?.label.orEmpty(),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Slider(
            value = sliderPosition,
            onValueChange = { sliderPosition = it },
            valueRange = 0f..(options.size - 1).toFloat(),
            steps = (options.size - 2).coerceAtLeast(0),
            onValueChangeFinished = {
                val finalIndex = sliderPosition.roundToInt().coerceIn(0, options.lastIndex)
                sliderPosition = finalIndex.toFloat()
                val picked = options[finalIndex]
                if (picked.id != selectedId) {
                    onSelect(picked.id)
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            options.forEachIndexed { i, opt ->
                Text(
                    opt.label,
                    fontSize = 11.sp,
                    color = if (i == sliderPosition.roundToInt()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (currentOption?.source?.isNotBlank() == true) {
            Text(currentOption.source, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
