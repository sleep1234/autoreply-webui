package dev.example.autoreply.ui

import android.app.Activity
import dev.example.autoreply.db.WeChatDb
import dev.example.autoreply.panel.BackRouter
import dev.example.autoreply.panel.PanelInjector

/**
 * 白名单设置面板入口（facade）——保持调用方 API 稳定：
 * - PopupMenuHook / MainHook：showSettingsPicker / dismissPicker / isShowing
 * - SettingsScreen：setBackHandler（面板内部 BACK 层级）
 * - ConversationPicker：queryConversationsBlocking
 *
 * 实现拆分在 panel/PanelInjector.kt（注入 + 生命周期 hook）、
 * panel/BackRouter.kt（BACK 层级）、db/WeChatDb.kt（会话查询）。
 */
object WhitelistLauncher {

    fun showSettingsPicker(activity: Activity) = PanelInjector.showSettingsPicker(activity)

    fun dismissPicker() = PanelInjector.dismissPicker()

    fun isShowing(): Boolean = PanelInjector.isShowing()

    fun setBackHandler(handler: (() -> Boolean)?) = BackRouter.setBackHandler(handler)

    fun queryConversationsBlocking(): List<WhitelistEntry> = WeChatDb.queryConversationsBlocking()
}
