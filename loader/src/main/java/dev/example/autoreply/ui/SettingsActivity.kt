package dev.example.autoreply.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.example.autoreply.ui.WhitelistStore

/**
 * 现代化设置面板 —— 独立 Activity，从模块 APK 启动。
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
fun SettingsScreen() {
    var selectedTab by remember { mutableStateOf(0) }
    val tabs = listOf("白名单", "关于")
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("台州电信物联网服务工具", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { (context as? Activity)?.finish() }) {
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
            0 -> WhitelistTab(padding)
            1 -> AboutTab(padding)
        }
    }
}

@Composable
private fun WhitelistTab(padding: PaddingValues) {
    var entries by remember { mutableStateOf(WhitelistStore.list()) }
    var query by remember { mutableStateOf("") }
    val context = LocalContext.current

    val filtered = remember(entries, query) {
        if (query.isBlank()) entries
        else entries.filter {
            it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
        }
    }

    Column(Modifier.padding(padding).fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索会话名或 wxid") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            leadingIcon = { Icon(Icons.Default.Search, null) },
        )

        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (entries.isEmpty()) "白名单为空，将自动回复所有会话" else "没有找到匹配的会话",
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(filtered, key = { it.id }) { entry ->
                    ListItem(
                        headlineContent = { Text(entry.name, fontWeight = FontWeight.Medium) },
                        supportingContent = {
                            Text(
                                (if (entry.isGroup) "群聊 · " else "私聊 · ") + entry.id,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        leadingContent = {
                            Icon(
                                if (entry.isGroup) Icons.Default.Group else Icons.Default.Person,
                                null,
                                tint = if (entry.isGroup) MaterialTheme.colorScheme.tertiary
                                       else MaterialTheme.colorScheme.primary,
                            )
                        },
                        trailingContent = {
                            IconButton(onClick = { WhitelistStore.remove(entry.id); entries = WhitelistStore.list() }) {
                                Icon(Icons.Default.Delete, "移除", tint = MaterialTheme.colorScheme.error)
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                    )
                    HorizontalDivider()
                }
            }
        }

        // 底部操作栏
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        WhitelistStore.setList(emptyList())
                        entries = emptyList()
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("清空白名单") }
                Button(
                    onClick = { (context as? Activity)?.finish() },
                    modifier = Modifier.weight(1f),
                ) { Text("完成") }
            }
        }
    }
}

@Composable
private fun AboutTab(padding: PaddingValues) {
    Column(Modifier.padding(padding).fillMaxSize().padding(24.dp)) {
        Icon(
            Icons.Default.Settings,
            null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(16.dp))
        Text("台州电信物联网服务工具", fontWeight = FontWeight.Bold, fontSize = 22.sp)
        Spacer(Modifier.height(8.dp))
        Text(
            "基于 LSPosed / Xposed 的微信 IoT 卡管理模块",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(32.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        val items = listOf(
            "查询卡片 — 查询 ICCID 或接入号详情" to Icons.Default.Search,
            "诊断卡片 — 诊断卡片网络状态" to Icons.Default.HealthAndSafety,
            "机卡解绑 — 解绑 IMEI（支持批量）" to Icons.Default.LinkOff,
            "白名单管理 — 配置自动回复范围" to Icons.Default.ContactMail,
        )
        items.forEach { (desc, icon) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Text(desc, fontSize = 15.sp)
            }
            Spacer(Modifier.height(12.dp))
        }

        Spacer(Modifier.height(24.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))
        Text("GitHub: sleep1234/autoreply-webui", fontSize = 13.sp, color = MaterialTheme.colorScheme.outline)
    }
}
