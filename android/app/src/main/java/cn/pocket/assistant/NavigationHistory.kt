package cn.pocket.assistant

/** Real visit history, shared by the toolbar and Android Back. */
data class NavigationHistory(val pages: List<String> = listOf("chat")) {
    init { require(pages.isNotEmpty() && pages.first() == "chat") }
    val current: String get() = pages.last()
    val canGoBack: Boolean get() = pages.size > 1
    fun open(page: String): NavigationHistory = if (page == current) this else copy(pages = pages + page)
    fun switchTab(tab: String): NavigationHistory = when {
        tab == "chat" -> NavigationHistory(listOf("chat"))
        tab == current -> this
        else -> NavigationHistory(listOf("chat", tab))
    }
    fun back(): NavigationHistory = if (canGoBack) copy(pages = pages.dropLast(1)) else this
}
