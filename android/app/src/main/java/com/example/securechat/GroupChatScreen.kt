package com.example.securechat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupChatScreen(onBack: () -> Unit) {
    var input by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var showManage by remember { mutableStateOf(false) }
    val group = ChatState.currentGroup
    val listState = rememberLazyListState()

    LaunchedEffect(ChatState.groupMessages.size) {
        if (ChatState.groupMessages.isNotEmpty()) {
            listState.scrollToItem(ChatState.groupMessages.size - 1)
        }
    }
    // If the group is dissolved/removed while we are viewing it, go back.
    LaunchedEffect(group) {
        if (group == null) onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(group?.name ?: "群聊") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "群操作")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("群管理") },
                            onClick = { menuOpen = false; showManage = true }
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(8.dp)
            ) {
                items(ChatState.groupMessages) { msg ->
                    MessageBubble(msg, showSender = true)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("消息") },
                    maxLines = 4,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = {
                        val t = input.trim()
                        if (t.isNotEmpty()) {
                            ChatState.sendGroupMessage(t)
                            input = ""
                        }
                    }
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "发送")
                }
            }
        }
    }

    if (showManage) {
        GroupManageDialog(onDismiss = { showManage = false })
    }
}

@Composable
private fun GroupManageDialog(onDismiss: () -> Unit) {
    val group = ChatState.currentGroup ?: return
    val isOwner = group.isOwner(ChatState.myId)
    var showAdd by remember { mutableStateOf(false) }
    val ownerName = group.members.firstOrNull { it.userId == group.ownerId }?.nickname ?: group.ownerId

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("群管理") },
        text = {
            Column {
                Text("群主: $ownerName", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.height(200.dp)) {
                    items(group.members) { m ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(m.nickname, Modifier.weight(1f))
                            if (isOwner && m.userId != ChatState.myId) {
                                TextButton(onClick = { ChatState.transferOwner(m.userId) }) {
                                    Text("设为群主")
                                }
                                TextButton(onClick = { ChatState.kickMember(m.userId) }) {
                                    Text("踢出", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { showAdd = true },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("拉人进群") }
                if (isOwner) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = {
                            ChatState.dissolveGroup()
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("解散群", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )

    if (showAdd) {
        AddMembersDialog(group, onDismiss = { showAdd = false })
    }
}

@Composable
private fun AddMembersDialog(group: Group, onDismiss: () -> Unit) {
    var selected by remember { mutableStateOf(setOf<String>()) }
    val candidates = ChatState.onlineUsers.filter { u ->
        group.members.none { it.userId == u.userId }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("拉人进群") },
        text = {
            if (candidates.isEmpty()) {
                Text("没有可拉入的在线用户", color = MaterialTheme.colorScheme.outline)
            }
            LazyColumn(Modifier.height(220.dp)) {
                items(candidates) { c ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selected = if (c.userId in selected) selected - c.userId
                                else selected + c.userId
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = c.userId in selected,
                            onCheckedChange = { checked ->
                                selected = if (checked) selected + c.userId else selected - c.userId
                            }
                        )
                        Text(c.nickname)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (selected.isNotEmpty()) ChatState.addMembers(selected.toList())
                    onDismiss()
                },
                enabled = selected.isNotEmpty()
            ) { Text("拉入") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
