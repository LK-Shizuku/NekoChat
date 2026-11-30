package com.example.securechat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsScreen(
    onOpenChat: () -> Unit,
    onOpenGroup: () -> Unit,
    onSettings: () -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    val chattedIds = ChatState.chattedContacts.map { it.userId }.toSet()
    val onlineOnly = ChatState.onlineUsers.filter { it.userId !in chattedIds }

    LaunchedEffect(Unit) {
        ChatState.ensureConnected(context)
        while (true) {
            if (ChatState.connState == ConnState.REGISTERED) {
                ChatState.listOnline()
            }
            delay(5000)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("联系人") },
                actions = {
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "设置")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(
                "昵称: ${ChatState.myNickname ?: ""}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索昵称") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { ChatState.search(query) },
                    enabled = ChatState.connState == ConnState.CONNECTED ||
                        ChatState.connState == ConnState.REGISTERED
                ) { Text("搜索") }
            }

            when {
                ChatState.connState == ConnState.CONNECTING -> Text(
                    "连接中…",
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
                ChatState.connState == ConnState.DISCONNECTED -> {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(
                            ChatState.error ?: "未连接",
                            color = MaterialTheme.colorScheme.error
                        )
                        Button(onClick = { ChatState.ensureConnected(context) }) {
                            Text("重新连接")
                        }
                    }
                }
                ChatState.error != null -> Text(
                    ChatState.error!!,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            LazyColumn(Modifier.fillMaxSize()) {
                if (ChatState.contacts.isNotEmpty()) {
                    item { SectionHeader("搜索结果") }
                    items(ChatState.contacts) { c ->
                        ContactRow(c, ChatState.unreadPeers[c.userId] ?: 0) {
                            ChatState.openChat(context, c)
                            onOpenChat()
                        }
                    }
                }
                if (ChatState.chattedContacts.isNotEmpty()) {
                    item { SectionHeader("联系人") }
                    items(ChatState.chattedContacts) { c ->
                        ContactRow(c, ChatState.unreadPeers[c.userId] ?: 0) {
                            ChatState.openChat(context, c)
                            onOpenChat()
                        }
                    }
                }
                if (ChatState.groups.isNotEmpty()) {
                    item { SectionHeader("群聊") }
                    items(ChatState.groups) { g ->
                        GroupRow(g, ChatState.unreadGroups[g.groupId] ?: 0) {
                            ChatState.openGroup(context, g)
                            onOpenGroup()
                        }
                    }
                }
                item { SectionHeader("在线用户") }
                items(onlineOnly) { c ->
                    ContactRow(c, ChatState.unreadPeers[c.userId] ?: 0) {
                        ChatState.openChat(context, c)
                        onOpenChat()
                    }
                }
                if (onlineOnly.isEmpty() && ChatState.groups.isEmpty() && ChatState.chattedContacts.isEmpty()) {
                    item {
                        Text(
                            "暂无在线用户",
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    )
}

@Composable
private fun ContactRow(c: Contact, unread: Int, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(c.nickname, style = MaterialTheme.typography.titleMedium)
            Text(
                if (c.online) "在线" else "离线",
                style = MaterialTheme.typography.bodySmall,
                color = if (c.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
            )
        }
        if (unread > 0) {
            Badge { Text(if (unread > 99) "99+" else "$unread") }
        }
    }
}

@Composable
private fun GroupRow(g: Group, unread: Int, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(g.name, style = MaterialTheme.typography.titleMedium)
            Text(
                "${g.members.size} 位成员",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline
            )
        }
        if (unread > 0) {
            Badge { Text(if (unread > 99) "99+" else "$unread") }
        }
    }
}
