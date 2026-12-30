package cn.pocket.assistant

import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextCompactor

/** Compatibility facade. Production requests should resolve the model's ContextBudget first. */
object TaskContext {
    @Deprecated("Use ContextBudget.resolve and one ContextCompactor per task")
    fun requestWindow(turns: List<Turn>, goal: String, budget: Int = 100_000): List<Turn> {
        return ContextCompactor().deterministicWindow(turns, goal, ContextBudget.legacyHistoryBudget(budget)).requireReady()
    }
}
