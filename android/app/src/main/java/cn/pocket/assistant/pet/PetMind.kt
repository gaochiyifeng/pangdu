package cn.pocket.assistant.pet

/**
 * Pet Behavior & State Engine (T20-05).
 * Pure Kotlin logic driven by internal state drives and external system/task events.
 */
class PetMind(
    var energy: Float = 100f,
    var mood: Float = 75f,
    var curiosity: Float = 50f,
    var closeness: Float = 50f,
    var boredom: Float = 20f,
    var activityScale: Float = 1.0f // 活跃度滑杆 0.5 - 2.0x
) {
    var currentAction: String = "idle"
    var bubbleText: String? = null
    var bubbleDurationMs: Long = 0L
    var justWokeUp: Boolean = false

    fun updateMinutes(elapsedMinutes: Float, isSleeping: Boolean = currentAction == "sleep") {
        val scaled = elapsedMinutes * activityScale.coerceIn(0.5f, 2.0f)
        if (isSleeping) {
            energy = (energy + 3.0f * scaled).coerceAtMost(100f)
            boredom = (boredom - 2.0f * scaled).coerceAtLeast(0f)
        } else {
            energy = (energy - 0.5f * scaled).coerceAtLeast(0f)
            boredom = (boredom + 1.5f * scaled).coerceAtMost(100f)
        }

        // Mood regresses 0.2 towards 60 per minute
        if (mood > 60f) mood = (mood - 0.2f * scaled).coerceAtLeast(60f)
        else if (mood < 60f) mood = (mood + 0.2f * scaled).coerceAtMost(60f)

        curiosity = (curiosity + 1.0f * scaled).coerceAtMost(100f)
    }

    /**
     * T20-05: Scores every optional action every cycle and selects the highest scoring action.
     */
    fun evaluateBestAction(hourOfDay: Int = 12): String {
        val isNight = hourOfDay >= 23 || hourOfDay < 7

        if (justWokeUp) {
            justWokeUp = false
            currentAction = "stretch"
            return "stretch"
        }

        val sleepScore = (100f - energy) * 1.2f + (if (isNight) 30f else 0f)
        val lookScore = curiosity * 0.9f
        val walkScore = boredom * 0.8f + curiosity * 0.3f
        val sitScore = (50f - boredom * 0.3f).coerceAtLeast(0f)
        val happyScore = if (mood > 80f) mood * 0.5f else 0f
        val idleScore = 40f

        val scores = listOf(
            "sleep" to sleepScore,
            "look" to lookScore,
            "walk" to walkScore,
            "sit" to sitScore,
            "happy" to happyScore,
            "idle" to idleScore
        )

        val best = scores.maxByOrNull { it.second }?.first ?: "idle"
        if (currentAction == "sleep" && best != "sleep") {
            justWokeUp = true
        }
        currentAction = best
        if (best == "look") curiosity = (curiosity - 30f).coerceAtLeast(0f)
        if (best == "walk" || best == "happy") boredom = (boredom - 20f).coerceAtLeast(0f)
        return best
    }

    // Direct event dispatch (T20-05 event triggers)
    fun onMorningScreenOn() {
        currentAction = "wave"
        bubbleText = "早上好！"
        bubbleDurationMs = 4000L
        mood = (mood + 5f).coerceAtMost(100f)
    }

    fun onChargingStarted() {
        currentAction = "happy"
        mood = (mood + 8f).coerceAtMost(100f)
    }

    fun onLowBattery() {
        currentAction = "sad"
        bubbleText = "我也快没电了…"
        bubbleDurationMs = 4000L
        energy = (energy - 20f).coerceAtLeast(0f)
    }

    fun onTaskStarted() {
        currentAction = "think"
        boredom = 0f
    }

    fun onFloatingPreviewShown() {
        currentAction = "work"
    }

    fun onApprovalRequired() {
        currentAction = "raise"
        bubbleText = "需要主人确认一下"
        bubbleDurationMs = 6000L
    }

    fun onTaskSuccess() {
        currentAction = "cheer"
        mood = (mood + 5f).coerceAtMost(100f)
    }

    fun onTaskFailed() {
        currentAction = "sad"
        mood = (mood - 5f).coerceAtLeast(0f)
    }

    fun onUserPetted() {
        currentAction = "happy"
        mood = (mood + 8f).coerceAtMost(100f)
        closeness = (closeness + 2f).coerceAtMost(100f)
        boredom = (boredom - 15f).coerceAtLeast(0f)
    }

    fun onUserTripleTapped() {
        currentAction = "angry"
        mood = (mood - 10f).coerceAtLeast(0f)
        bubbleText = "别再戳啦！"
        bubbleDurationMs = 3000L
    }

    // Cross-device AI Companion Event Bridge (PC AI Commander / Mika / Workbench)
    fun onPcAgentCompleted(agentLabel: String, success: Boolean) {
        val label = agentLabel.ifBlank { "电脑智能体" }.take(14)
        if (success) {
            currentAction = "cheer"
            mood = (mood + 6f).coerceAtMost(100f)
            boredom = (boredom - 12f).coerceAtLeast(0f)
            bubbleText = "$label 已完工！"
        } else {
            currentAction = "sad"
            mood = (mood - 4f).coerceAtLeast(0f)
            bubbleText = "$label 遇到问题了"
        }
        bubbleDurationMs = 5500L
    }

    fun onPcApprovalPending(agentLabel: String) {
        val label = agentLabel.ifBlank { "电脑任务" }.take(14)
        currentAction = "raise"
        boredom = 0f
        bubbleText = "$label 等你审批 y/n"
        bubbleDurationMs = 7000L
    }

    fun onMikaActionStep(summary: String) {
        currentAction = "work"
        boredom = 0f
        bubbleText = summary.trim().take(18).ifBlank { "正在替你操作手机…" }
        bubbleDurationMs = 4000L
    }

    fun onWorkbenchArtifactReady(title: String) {
        currentAction = "happy"
        mood = (mood + 5f).coerceAtMost(100f)
        bubbleText = "产物「${title.trim().take(10)}」已生成"
        bubbleDurationMs = 5000L
    }
}
