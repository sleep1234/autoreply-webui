package dev.example.autoreply.panel

/**
 * 面板内部 BACK 处理器注册表（由 Compose 层注册）：
 * - 返回 true = 面板自己消费了返回（如从「添加会话」子页面回到白名单主页）
 * - 返回 false / 未注册 = 外层应关闭整个面板
 */
object BackRouter {

    @Volatile private var backHandler: (() -> Boolean)? = null

    fun setBackHandler(handler: (() -> Boolean)?) {
        backHandler = handler
    }

    fun handleBack(): Boolean = backHandler?.invoke() ?: false

    /** 面板关闭时调用，防止 handler 残留 */
    fun clear() {
        backHandler = null
    }
}
