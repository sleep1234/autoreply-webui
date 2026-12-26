package dev.example.autoreply.ui

import android.app.Activity
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import dev.example.autoreply.hook.WeDatabaseApi
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 设置面板：由 PopupMenuHook 点击「自动回复白名单」菜单项后触发。
 *
 * ★ 注入微信自己的视图层级（activity 的 content 容器），不是系统浮窗：
 *   - 返回键：面板显示时消费 BACK，先关面板回到上一层；关闭后正常透传微信
 *   - 退出到桌面手势：面板是微信 DecorView 的子视图，随微信 Activity 一起销毁，
 *     整个微信退到桌面（和参考仓库行为一致）
 */
object WhitelistLauncher {

    private const val TAG = "[Whitelist]"

    @Volatile private var pickerView: ComposeView? = null
    @Volatile private var pickerOwner: XposedLifecycleOwner? = null

    /**
     * 面板内部 BACK 处理器（由 Compose 层注册）：
     * 返回 true = 面板自己消费了返回（如从「添加会话」子页面回到白名单主页），
     * 返回 false / 未注册 = 外层应关闭整个面板。
     */
    @Volatile private var backHandler: (() -> Boolean)? = null

    fun setBackHandler(handler: (() -> Boolean)?) {
        backHandler = handler
    }

    fun handleBack(): Boolean = backHandler?.invoke() ?: false

    /** 已挂过返回键/onDestroy hook 的 Activity 类，避免重复 hook */
    private val hookedClasses = Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

    fun isShowing(): Boolean = pickerView != null

    fun showSettingsPicker(activity: Activity) {
        // 旧面板若已随宿主 activity 销毁（parent 为 null），先清理再重新展示
        val stale = pickerView?.takeIf { it.parent == null }
        if (stale != null) {
            pickerView = null
            pickerOwner?.onDestroy()
            pickerOwner = null
        }
        if (pickerView != null) {
            dismissPicker()
        }

        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: run {
            XposedBridge.log("$TAG 找不到 content 容器")
            return
        }
        val screenHeight = activity.resources.displayMetrics.heightPixels
        val panelHeight = (screenHeight * 0.85f).toInt()

        val owner = XposedLifecycleOwner.create()
        pickerOwner = owner

        val view = ComposeView(activity).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val ctx = LocalContext.current
                val dark = isSystemInDarkTheme()
                val colorScheme = if (dark) dynamicDarkColorScheme(ctx)
                                  else dynamicLightColorScheme(ctx)
                MaterialTheme(colorScheme = colorScheme) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
                        shape = MaterialTheme.shapes.large,
                        tonalElevation = 3.dp,
                    ) {
                        Box(Modifier.fillMaxSize().padding(16.dp)) {
                            SettingsScreen(onClose = { dismissPicker() })
                        }
                    }
                }
            }
        }

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            panelHeight,
            Gravity.BOTTOM,
        )
        content.addView(view, params)
        pickerView = view

        hookActivityLifecycle(activity)
        XposedBridge.log("$TAG 设置面板已打开（注入微信视图层级，底部面板）")
    }

    /**
     * 挂两类 hook（按 Activity 类去重）：
     * 1. dispatchKeyEvent / onBackPressed：面板显示时消费返回，先关面板
     * 2. onDestroy：宿主 activity 销毁（退出到桌面）→ 面板随微信一起消失
     */
    private fun hookActivityLifecycle(activity: Activity) {
        val clazz = activity.javaClass
        if (!hookedClasses.add(clazz)) return

        XposedHelpers.findAndHookMethod(clazz, "dispatchKeyEvent", KeyEvent::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (pickerView == null) return
                    val event = param.args[0] as? KeyEvent ?: return
                    if (event.keyCode == KeyEvent.KEYCODE_BACK &&
                        event.action == KeyEvent.ACTION_DOWN) {
                        // 面板内部层级（如「添加会话」子页面）自己消费返回回上一级；
                        // 根页面时 handleBack()=false → 关闭整个面板
                        if (!handleBack()) dismissPicker()
                        param.result = true   // 消费掉，微信不收到这次返回
                    }
                }
            })

        runCatching {
            XposedHelpers.findAndHookMethod(clazz, "onBackPressed",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (pickerView != null) {
                            dismissPicker()
                            param.result = true
                        }
                    }
                })
        }.onFailure {
            // 部分 Activity 基类没实现 onBackPressed（final/不存在），dispatchKeyEvent 已够
            XposedBridge.log("$TAG onBackPressed hook 跳过: ${it.message}")
        }

        XposedHelpers.findAndHookMethod(clazz, "onDestroy",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val v = pickerView ?: return
                    // 宿主 activity 销毁 → 面板引用清掉（视图本身随 DecorView 一起销毁）
                    if (v.context is Activity) {
                        (v.parent as? ViewGroup)?.removeView(v)
                        pickerView = null
                        pickerOwner?.onDestroy()
                        pickerOwner = null
                    }
                }
            })
    }

    fun dismissPicker() {
        val view = pickerView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        pickerView = null
        pickerOwner?.onDestroy()
        pickerOwner = null
        backHandler = null
        XposedBridge.log("$TAG 设置面板已关闭")
    }

    /**
     * 查询微信会话列表（主线程安全调用）。
     */
    fun queryConversationsBlocking(): List<WhitelistEntry> {
        return if (WeDatabaseApi.isReady) WeDatabaseApi.queryConversations() else emptyList()
    }
}

class XposedLifecycleOwner private constructor() :
    LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore = ViewModelStore()
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    fun onCreate() {
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    fun onStart() = lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    fun onResume() = lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    fun onPause() = lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
    fun onStop() = lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)

    fun onDestroy() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        viewModelStore.clear()
    }

    companion object {
        fun create(): XposedLifecycleOwner =
            XposedLifecycleOwner().apply { onCreate(); onStart(); onResume() }
    }
}
