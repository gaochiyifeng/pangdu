package cn.pocket.assistant.device

enum class AppDecision { ALLOW, ASK, DENY }

data class AppControlPolicy(
    val decision: AppDecision = AppDecision.ASK,
    val read: Boolean = true,
    val act: Boolean = false,
    val write: Boolean = false,
    val confirmSensitive: Boolean = true
) {
    fun permits(tool: String): Boolean {
        if (decision == AppDecision.DENY || !read) return false
        return when (tool) {
            "read_screen", "capture_screen" -> true
            "input_text" -> act && write
            "open_app", "click_node", "scroll_node", "go_back", "go_home", "click_point", "swipe_screen" -> act
            else -> false
        }
    }
}

/** Persistent ALLOW is checked against the current policy on every action; ASK is task-local. */
class TaskApprovalRegistry {
    var goal: String? = null; private set
    private var generation = 0L
    private val approvals = mutableMapOf<String, AppControlPolicy>()
    private val revoked = mutableSetOf<String>()

    @Synchronized fun begin(goal: String) { generation++; this.goal = goal.take(2000); approvals.clear(); revoked.clear() }
    @Synchronized fun end() { generation++; goal = null; approvals.clear(); revoked.clear() }
    @Synchronized fun revision(): Long = generation
    @Synchronized fun isActive(): Boolean = goal != null
    @Synchronized fun revoke(packageName: String) { generation++; approvals.remove(packageName); revoked.add(packageName) }
    @Synchronized fun grant(packageName: String, policy: AppControlPolicy, revision: Long): Boolean {
        if (revision != generation || !isActive() || packageName in revoked || policy.decision == AppDecision.DENY) return false
        approvals[packageName] = policy
        return true
    }
    @Synchronized fun permits(packageName: String, policy: AppControlPolicy, tool: String): Boolean =
        isActive() && packageName !in revoked && policy.permits(tool) &&
            (policy.decision == AppDecision.ALLOW || approvals[packageName] == policy)
}

/** Pure conversion keeps hardware rounding predictable and directly testable. */
object DeviceValueRules {
    fun volumeIndex(percent: Int, minimum: Int, maximum: Int): Int {
        require(percent in 0..100 && maximum >= minimum) { "音量必须为 0–100%。" }
        return minimum + kotlin.math.round((maximum - minimum) * percent / 100.0).toInt()
    }
    fun volumePercent(index: Int, minimum: Int, maximum: Int): Int =
        if (maximum <= minimum) 0 else kotlin.math.round((index - minimum) * 100.0 / (maximum - minimum)).toInt().coerceIn(0, 100)
}
/** Conservative local deny rules, in addition to instructions sent to the model. */
object DeviceSafety {
    private val forbiddenText = Regex(
        "支付|付款|转账|充值|汇款|收款码|银行卡|确认购买|立即购买|提交订单|确认订单|立即下单|购买会员|开通会员|订阅并|确认交易|" +
            "\\b(pay(?:ment)?|transfer|recharge|checkout|place\\s+order|confirm\\s+purchase|buy\\s+now|subscribe)\\b",
        RegexOption.IGNORE_CASE
    )
    private val sensitiveMutation = Regex(
        "删除|清空|注销|退出账号|发送|提交|授权|允许安装|卸载|恢复出厂|\\b(delete|erase|send|submit|uninstall|factory\\s+reset)\\b",
        RegexOption.IGNORE_CASE
    )
    private val financialPackage = Regex("(^|[._])(alipay|wallet|bank|banking|pay|payment|finance)([._]|$)|com\\.eg\\.android\\.AlipayGphone", RegexOption.IGNORE_CASE)
    fun isPaymentText(text: String): Boolean = forbiddenText.containsMatchIn(text)
    fun isSensitiveMutation(text: String): Boolean = sensitiveMutation.containsMatchIn(text)
    fun isFinancialPackage(packageName: String): Boolean = financialPackage.containsMatchIn(packageName)
    fun validCoordinate(value: Double): Boolean = value.isFinite() && value in 0.0..1000.0
}
