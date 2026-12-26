package dev.example.autoreply.ui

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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 现代化设置面板 —— 独立 Activity（桌面图标入口）+ 微信内底部面板 overlay 共用此 Screen。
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
    val tabs = listOf("白名单", "关于")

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
            0 -> WhitelistTab(padding, onClose)
            1 -> AboutTab(padding)
        }
    }
}

/**
 * 白名单页：当前白名单列表（可移除）+ 「添加会话」勾选模式。
 */
@Composable
private fun WhitelistTab(padding: PaddingValues, onClose: () -> Unit) {
    var entries by remember { mutableStateOf(WhitelistStore.list()) }
    var pickerMode by remember { mutableStateOf(false) }

    if (pickerMode) {
        // 子页面：BACK 由面板自己消费（回到白名单主页），不关闭整个面板
        LaunchedEffect(pickerMode) {
            WhitelistLauncher.setBackHandler { pickerMode = false; true }
        }
        ConversationPicker(onConfirm = { added ->
            WhitelistStore.setList(entries + added)
            entries = WhitelistStore.list()
            pickerMode = false
        }, onBack = { pickerMode = false })
    } else {
        LaunchedEffect(pickerMode) {
            // 根页面：BACK 交给外层关闭整个面板
            WhitelistLauncher.setBackHandler(null)
        }
        Column(Modifier.padding(padding).fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "白名单会话 ${entries.size} 个",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { pickerMode = true }) {
                    Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(4.dp))
                    Text("添加会话", color = MaterialTheme.colorScheme.primary)
                }
            }

            if (entries.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "白名单为空，将自动回复所有会话",
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(entries, key = { it.id }) { entry ->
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
                                IconButton(onClick = {
                                    WhitelistStore.remove(entry.id)
                                    entries = WhitelistStore.list()
                                }) {
                                    Icon(Icons.Default.Delete, "移除", tint = MaterialTheme.colorScheme.error)
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                        )
                        HorizontalDivider()
                    }
                }
            }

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
                    Button(onClick = onClose, modifier = Modifier.weight(1f)) { Text("完成") }
                }
            }
        }
    }
}

/**
 * 会话勾选模式：查微信 DB 列出全部会话，勾选后合并进白名单。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationPicker(onConfirm: (List<WhitelistEntry>) -> Unit, onBack: () -> Unit) {
    var conversations by remember { mutableStateOf<List<WhitelistEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            conversations = WhitelistLauncher.queryConversationsBlocking()
            loading = false
        }
    }

    val whitelistedIds = remember { WhitelistStore.list().map { it.id }.toSet() }
    val filtered = remember(conversations, query) {
        if (query.isBlank()) conversations
        else conversations.filter {
            it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("添加会话到白名单", fontWeight = FontWeight.Bold)
                        Text(
                            "已选 ${selected.size} 个 · 白名单中 ${whitelistedIds.size} 个",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = { selected = filtered.map { it.id }.toSet() },
                        modifier = Modifier.weight(1f),
                    ) { Text("全选") }
                    OutlinedButton(
                        onClick = { selected = emptySet() },
                        modifier = Modifier.weight(1f),
                    ) { Text("清空选择") }
                    Button(
                        onClick = {
                            val toAdd = conversations.filter { it.id in selected && it.id !in whitelistedIds }
                            onConfirm(toAdd)
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("保存添加") }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索会话名或 wxid") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                leadingIcon = { Icon(Icons.Default.Search, null) },
            )

            if (loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("没有找到会话", color = MaterialTheme.colorScheme.outline)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(filtered, key = { it.id }) { conv ->
                        val checked = conv.id in selected
                        val already = conv.id in whitelistedIds
                        Surface(
                            onClick = {
                                selected = if (checked) selected - conv.id else selected + conv.id
                            },
                            modifier = Modifier.fillMaxWidth(),
                            color = if (checked) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surface,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (conv.isGroup) Icons.Default.Group else Icons.Default.Person,
                                    contentDescription = null,
                                    tint = if (conv.isGroup) MaterialTheme.colorScheme.tertiary
                                           else MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(conv.name, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                                    Text(
                                        (if (conv.isGroup) "群聊 · " else "私聊 · ") + conv.id,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (already) {
                                    Text(
                                        "已在白名单",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Checkbox(checked = checked, onCheckedChange = null)
                            }
                        }
                    }
                }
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
