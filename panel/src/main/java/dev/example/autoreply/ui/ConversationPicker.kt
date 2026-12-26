package dev.example.autoreply.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 会话勾选模式：查微信 DB 列出全部会话，勾选后合并进白名单。
 * ★ 纯 Column 布局（顶栏 Row + 搜索框 + LazyColumn weight(1f) + 底部按钮行），
 *   由 SettingsScreen 顶层直接渲染，不套 Scaffold。
 */
@Composable
fun ConversationPicker(onConfirm: (List<WhitelistEntry>) -> Unit, onBack: () -> Unit) {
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

    Column(Modifier.fillMaxSize()) {
        // 顶栏（自带返回，回到白名单主页）
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
            }
            Column(Modifier.weight(1f)) {
                Text("添加会话到白名单", fontWeight = FontWeight.Bold)
                Text(
                    "已选 ${selected.size} 个 · 白名单中 ${whitelistedIds.size} 个",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider()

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
                modifier = Modifier.weight(1f),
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
                    HorizontalDivider()
                }
            }
        }

        // 底部按钮行（保存 → 合并进白名单）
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
    }
}
