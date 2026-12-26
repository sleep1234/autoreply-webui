package dev.example.autoreply.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 白名单选择器 —— 微信进程内弹窗（现代化 Material3 Scaffold）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhitelistScreen(
    initialConversations: List<WhitelistEntry>? = null,
    onClose: (() -> Unit)? = null,
) {
    var entries by remember { mutableStateOf(WhitelistStore.list()) }
    var selected by remember { mutableStateOf(WhitelistStore.list().map { it.id }.toSet()) }
    var query by remember { mutableStateOf("") }

    val conversations = initialConversations ?: entries
    val filtered = remember(conversations, query) {
        if (query.isBlank()) conversations
        else conversations.filter {
            it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
        }
    }

    fun refresh() {
        entries = WhitelistStore.list()
        selected = entries.map { it.id }.toSet()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("自动回复白名单", fontWeight = FontWeight.Bold)
                        Text(
                            "已选 ${selected.size} 个会话",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    if (onClose != null) {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Default.Close, "关闭")
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (initialConversations != null) {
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
                            onClick = {
                                selected = emptySet()
                                WhitelistStore.setList(emptyList())
                                refresh()
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) { Text("清空") }
                        Button(
                            onClick = {
                                val saved = conversations.filter { it.id in selected }
                                WhitelistStore.setList(saved)
                                refresh()
                                onClose?.invoke()
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("保存") }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (initialConversations != null) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索会话名或 wxid") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                )
            }

            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (initialConversations != null) "没有找到会话" else "白名单为空，将自动回复所有会话",
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(filtered, key = { it.id }) { conv ->
                        val checked = conv.id in selected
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
                                Checkbox(checked = checked, onCheckedChange = null)
                            }
                        }
                    }
                }
            }
        }
    }
}
