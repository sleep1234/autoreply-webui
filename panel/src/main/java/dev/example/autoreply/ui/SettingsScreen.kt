package dev.example.autoreply.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContactMail
import androidx.compose.material.icons.filled.Info
import androidx.compose.ui.text.font.FontWeight

/**
 * 现代化设置面板 —— 独立 Activity（桌面图标入口）+ 微信内注入面板共用此 Screen。
 * 展示白名单 + 模块信息，支持深色模式。
 */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SettingsScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onClose: () -> Unit = {}) {
    var selectedTab by remember { mutableStateOf(0) }
    var pickerMode by remember { mutableStateOf(false) }
    val tabs = listOf("白名单", "关于")

    // ★ picker 模式：整个面板只渲染 ConversationPicker（不套外层 Scaffold）。
    //   实测嵌套 Scaffold 时内层 topBar/bottomBar 在注入面板里不渲染，
    //   由顶层直接切换可保证顶栏返回按钮和底部按钮行一定可见。
    if (pickerMode) {
        LaunchedEffect(pickerMode) {
            WhitelistLauncher.setBackHandler { pickerMode = false; true }
        }
        ConversationPicker(
            onConfirm = { added ->
                WhitelistStore.setList(WhitelistStore.list() + added)
                pickerMode = false
            },
            onBack = { pickerMode = false },
        )
        return
    }

    LaunchedEffect(Unit) {
        // 根页面：BACK 交给外层关闭整个面板
        WhitelistLauncher.setBackHandler(null)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("台州电信物联网服务工具", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { onClose() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { index, title ->
                    NavigationBarItem(
                        icon = { Icon(if (index == 0) Icons.Default.ContactMail else Icons.Default.Info, title) },
                        label = { Text(title) },
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                    )
                }
            }
        },
    ) { padding ->
        when (selectedTab) {
            0 -> WhitelistTab(padding, onClose, onOpenPicker = { pickerMode = true })
            1 -> AboutTab(padding)
        }
    }
}
