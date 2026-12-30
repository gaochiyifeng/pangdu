package cn.pocket.assistant.mika

enum class StartRoute(val title: String, val description: String) {
    ROOT("直接启动", "检测到本机已有 Root 权限，可直接拉起后台执行内核。"),
    WIRELESS_PAIRING("无线配对", "当前已连接 Wi-Fi，推荐通过系统无线调试配对启动。"),
    TCP_RESUME("直接恢复", "已探测到本地调试通道，无需 Wi-Fi 即可直接恢复后台内核。"),
    HOTSPOT_OR_USB("连接热点或电脑 USB 启动", "当前未连接 Wi-Fi。连接任意 Wi-Fi（或他人手机热点，不需要能上网）即可配对；或使用电脑 USB 运行启动脚本。")
}

/**
 * Recommends the optimal startup path for Mika execution helper.
 * 1. Root -> direct start
 * 2. Connected Wi-Fi -> wireless debugging pairing
 * 3. Disconnected Wi-Fi but TCP available -> resume directly
 * 4. Neither -> prompt Wi-Fi / hotspot / PC USB
 */
fun recommendStart(root: Boolean, wifi: Boolean, tcp: Boolean): StartRoute = when {
    root -> StartRoute.ROOT
    wifi -> StartRoute.WIRELESS_PAIRING
    tcp -> StartRoute.TCP_RESUME
    else -> StartRoute.HOTSPOT_OR_USB
}
