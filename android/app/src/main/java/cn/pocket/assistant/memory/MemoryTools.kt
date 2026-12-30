package cn.pocket.assistant.memory

import android.content.Context
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * T40-06: Character Persona Card loaded from assets/characters/<id>.json.
 */
data class PersonaCard(
    val id: String,
    val name: String,
    val callUser: String,
    val personality: String,
    val speech: String,
    val likes: List<String>,
    val dislikes: List<String>,
    val boundaries: String
) {
    fun toPromptLine(customCallUser: String? = null, customSupplement: String = ""): String {
        val call = customCallUser?.takeIf { it.isNotBlank() } ?: callUser
        val base = "你是$name，对用户的称呼是“$call”。性格：$personality。说话方式：$speech。喜好：${likes.joinToString("、")}；不喜欢：${dislikes.joinToString("、")}。边界：$boundaries。"
        return if (customSupplement.isBlank()) base else "$base 补充设定：${customSupplement.take(500)}"
    }

    companion object {
        fun parse(jsonStr: String): PersonaCard {
            val o = JSONObject(jsonStr)
            val likesArr = o.optJSONArray("likes") ?: JSONArray()
            val dislikesArr = o.optJSONArray("dislikes") ?: JSONArray()
            val dogOnly = cn.pocket.assistant.BuildConfig.DOG_ONLY
            return PersonaCard(
                id = if (dogOnly) "dog" else o.optString("id", "dog"),
                name = if (dogOnly) "胖嘟狗" else o.optString("name", "胖嘟狗"),
                callUser = o.optString("call_user", "主人"),
                personality = o.optString("personality", "忠诚、热血、可靠、有点憨的伙伴"),
                speech = o.optString("speech", "语气爽朗利落，句子简洁"),
                likes = (0 until likesArr.length()).map { likesArr.getString(it) },
                dislikes = (0 until dislikesArr.length()).map { dislikesArr.getString(it) },
                boundaries = o.optString("boundaries", "不假装是真人；不说自己有身体或线下见面")
            )
        }

        fun load(context: Context, characterId: String): PersonaCard {
            return runCatching {
                val text = context.assets.open("characters/dog.json").bufferedReader().use { it.readText() }
                parse(text)
            }.getOrElse {
                PersonaCard("dog", "胖嘟狗", "主人", "忠诚、热血、可靠、有点憨的伙伴", "语气爽朗利落，句尾偶尔带“汪”", listOf("奔跑", "帮主人省钱"), listOf("没电"), "不假装是真实生物")
            }
        }
    }
}

/**
 * T40-07: Proactive Greeting Engine ("主动来找你").
 * - Checks 5 trigger conditions: morning, event (today/tomorrow), anniversary, long_no_talk (>3 days & closeness>40), good_night.
 * - Restraint rules:
 *   1. Quiet hours -> never send.
 *   2. Default max 3 per day.
 *   3. If unrespondedStreak >= 3 -> max 1 per day.
 *   4. If unrespondedStreak >= 6 -> only "event" trigger allowed.
 */
object ProactiveGreetingEngine {
    enum class TriggerKind(val id: String, val label: String) {
        MORNING("morning", "早安问候"),
        EVENT("event", "记得的事件提醒"),
        ANNIVERSARY("anniversary", "纪念日与生日"),
        LONG_NO_TALK("long_no_talk", "好久没聊问候"),
        GOOD_NIGHT("good_night", "晚安问候")
    }

    data class ProactiveDecision(
        val kind: TriggerKind,
        val message: String
    )

    fun evaluate(
        characterId: String,
        hourOfDay: Int,
        todayDate: String,
        tomorrowDate: String,
        quietHours: Boolean,
        sentTodayCount: Int,
        unrespondedStreak: Int,
        enabledKinds: Set<TriggerKind>,
        relationship: RelationshipState,
        activeMemories: List<MemoryItem>,
        talkedToday: Boolean,
        nowMs: Long
    ): ProactiveDecision? {
        if (quietHours) return null
        val dailyCap = when {
            unrespondedStreak >= 6 -> 1
            unrespondedStreak >= 3 -> 1
            else -> 3
        }
        if (sentTodayCount >= dailyCap) return null

        val allowed = if (unrespondedStreak >= 6) {
            enabledKinds.intersect(setOf(TriggerKind.EVENT))
        } else {
            enabledKinds
        }
        if (allowed.isEmpty()) return null

        val call = relationship.nicknameForUser?.takeIf { it.isNotBlank() } ?: "主人"
        val isDog = characterId == "dog"

        // 1. Remembered Event (today or tomorrow)
        if (TriggerKind.EVENT in allowed) {
            val upcoming = activeMemories.firstOrNull {
                it.kind == MemoryKind.EVENT && (it.eventDate == todayDate || it.eventDate == tomorrowDate)
            }
            if (upcoming != null) {
                val whenWord = if (upcoming.eventDate == todayDate) "今天" else "明天"
                val msg = if (isDog) {
                    "$call，记得${whenWord}有「${upcoming.content.take(20)}」哦，加油汪！"
                } else {
                    "$call，提醒一下${whenWord}有「${upcoming.content.take(20)}」，提前准备别慌张哦。"
                }
                return ProactiveDecision(TriggerKind.EVENT, msg.take(40))
            }
        }

        // 2. Morning greeting (hour 6..10)
        if (TriggerKind.MORNING in allowed && hourOfDay in 6..10 && !talkedToday) {
            val msg = if (isDog) "早呀$call！今天也精神百倍，有事随时叫我汪！" else "早呀$call，新的一天开始啦，有事随时吩咐我。"
            return ProactiveDecision(TriggerKind.MORNING, msg.take(40))
        }

        // 3. Anniversary / Streak milestone (10, 30, 100 days)
        if (TriggerKind.ANNIVERSARY in allowed && relationship.streakDays in setOf(7, 30, 100, 365)) {
            val msg = if (isDog) "今天是我们连续聊天的第 ${relationship.streakDays} 天啦汪！" else "不知不觉已经连续聊了 ${relationship.streakDays} 天，谢谢你一直都在。"
            return ProactiveDecision(TriggerKind.ANNIVERSARY, msg.take(40))
        }

        // 4. Long time no talk (> 3 days and closeness > 40)
        if (TriggerKind.LONG_NO_TALK in allowed && relationship.closeness > 40 && relationship.lastTalkAt != null) {
            val daysSince = (nowMs - relationship.lastTalkAt) / (24 * 3600 * 1000L)
            if (daysSince >= 3) {
                val msg = if (isDog) "好几天没见到${call}了，最近很忙吗汪？" else "好几天没见到${call}了，最近忙吗？要注意休息呀。"
                return ProactiveDecision(TriggerKind.LONG_NO_TALK, msg.take(40))
            }
        }

        // 5. Good night (hour 22..23 and talkedToday)
        if (TriggerKind.GOOD_NIGHT in allowed && hourOfDay in 22..23 && talkedToday) {
            val msg = if (isDog) "今天辛苦啦$call，早点休息晚安汪！" else "今天辛苦了$call，放下手机早点睡吧，晚安。"
            return ProactiveDecision(TriggerKind.GOOD_NIGHT, msg.take(40))
        }

        return null
    }
}

/**
 * T40-08: Memory tools exposed to the model:
 * - memory_search(query)
 * - memory_save(kind, content, event_date?)
 * - memory_forget(query) -> returns matching candidates for user confirmation without deleting directly!
 */
object MemoryTools {
    const val SEARCH = "memory_search"
    const val SAVE = "memory_save"
    const val FORGET = "memory_forget"

    fun specs(): List<ToolSpec> = listOf(
        ToolSpec(
            name = SEARCH,
            description = "检索本地长期记忆库（含已归档记忆）。当用户问起以前的偏好、约定、纪念日或历史事件时调用。",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("query", JSONObject().put("type", "string").put("description", "检索关键词")))
                .put("required", JSONArray().put("query"))
        ),
        ToolSpec(
            name = SAVE,
            description = "将用户明确要求记住的资料、偏好、事件或约定写入本机长期记忆库（敏感信息会自动拒绝）。",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("kind", JSONObject().put("type", "string").put("description", "profile | preference | fact | event | rule | moment"))
                    .put("content", JSONObject().put("type", "string").put("description", "一句话记忆内容，不超过300字"))
                    .put("event_date", JSONObject().put("type", "string").put("description", "可选日期 YYYY-MM-DD")))
                .put("required", JSONArray().put("kind").put("content"))
        ),
        ToolSpec(
            name = FORGET,
            description = "当用户说“忘掉xxx”“别记这个”时调用。只返回匹配到的候选记忆供用户确认，不直接静默删除。",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("query", JSONObject().put("type", "string").put("description", "要遗忘的记忆关键词")))
                .put("required", JSONArray().put("query"))
        )
    )

    fun handles(name: String): Boolean = name == SEARCH || name == SAVE || name == FORGET

    fun execute(call: ToolCall, db: MemoryDbHelper, onModified: () -> Unit = {}): String {
        val args = runCatching { JSONObject(call.arguments) }.getOrDefault(JSONObject())
        return when (call.name) {
            SEARCH -> {
                val q = args.optString("query", "").trim()
                val matches = if (q.isBlank()) db.listActive(10) else db.retrieveRelevant(q, 10)
                val arr = JSONArray()
                for (m in matches) {
                    arr.put(JSONObject().apply {
                        put("id", m.id)
                        put("kind", m.kind.id)
                        put("content", m.content)
                        if (m.eventDate != null) put("event_date", m.eventDate)
                        put("status", m.status)
                    })
                }
                JSONObject().put("ok", true).put("count", matches.size).put("items", arr).toString()
            }
            SAVE -> {
                val content = args.optString("content", "").trim().take(300)
                if (content.isBlank()) {
                    return JSONObject().put("ok", false).put("message", "记忆内容不能为空").toString()
                }
                if (MemoryExtractor.containsSensitiveInfo(content)) {
                    return JSONObject().put("ok", false).put("message", "包含密码、卡号或身份证等敏感信息，按安全规则不予保存").toString()
                }
                val kind = MemoryKind.fromId(args.optString("kind", "preference"))
                val eventDate = args.optString("event_date", "").trim().takeIf { it.isNotBlank() }
                val item = MemoryItem(
                    id = "mem_" + UUID.randomUUID().toString().replace("-", "").take(16),
                    kind = kind,
                    content = content,
                    eventDate = eventDate,
                    importance = 4,
                    confidence = 1.0f,
                    pinned = true
                )
                db.insertOrUpdate(item)
                onModified()
                JSONObject().put("ok", true).put("id", item.id).put("saved", content).toString()
            }
            FORGET -> {
                val q = args.optString("query", "").trim()
                val candidates = if (q.isBlank()) emptyList() else db.searchCandidates(q, 5)
                val arr = JSONArray()
                for (c in candidates) {
                    arr.put(JSONObject().put("id", c.id).put("kind", c.kind.label).put("content", c.content))
                }
                // T40-08: Only return candidates for user confirmation, never auto-delete without user confirmation!
                JSONObject()
                    .put("ok", true)
                    .put("requires_confirmation", true)
                    .put("candidates", arr)
                    .put("message", if (candidates.isEmpty()) "未找到匹配的记忆条目" else "找到 ${candidates.size} 条匹配记忆，请向用户确认或引导用户在记忆页点击删除。")
                    .toString()
            }
            else -> JSONObject().put("ok", false).put("message", "未知记忆工具").toString()
        }
    }
}
