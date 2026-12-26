package dev.example.autoreply.db

import dev.example.autoreply.hook.WeDatabaseApi
import dev.example.autoreply.ui.WhitelistEntry

/**
 * 微信会话查询（供白名单「添加会话」页使用）。
 */
object WeChatDb {

    /** 查询微信会话列表（主线程安全调用）。 */
    fun queryConversationsBlocking(): List<WhitelistEntry> {
        return if (WeDatabaseApi.isReady) WeDatabaseApi.queryConversations() else emptyList()
    }
}
