package com.example.securechat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermission()
        setContent {
            SecureChatTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AppNavHost()
                    val update = ChatState.updateInfo
                    if (update != null) {
                        UpdateDialog(update)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ChatState.isForeground = true
    }

    override fun onStop() {
        super.onStop()
        ChatState.isForeground = false
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }
}

@Composable
private fun UpdateDialog(update: UpdateInfo) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = { ChatState.dismissUpdate() },
        title = { Text("发现新版本 ${update.version}") },
        text = { Text("有新版本可用，是否前往下载更新？") },
        confirmButton = {
            TextButton(onClick = {
                ChatState.dismissUpdate()
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.url)))
                }
            }) { Text("去更新") }
        },
        dismissButton = {
            TextButton(onClick = { ChatState.dismissUpdate() }) { Text("稍后") }
        }
    )
}

@Composable
fun AppNavHost() {
    val nav = rememberNavController()
    val context = LocalContext.current
    val start = remember { if (Prefs.userId(context) != null) "contacts" else "setup" }

    NavHost(navController = nav, startDestination = start) {
        composable("setup") {
            SetupScreen(
                onConnected = {
                    nav.navigate("contacts") {
                        popUpTo("setup") { inclusive = true }
                    }
                },
                onSettings = { nav.navigate("settings") }
            )
        }
        composable("contacts") {
            ContactsScreen(
                onOpenChat = { nav.navigate("chat") },
                onOpenGroup = { nav.navigate("group_chat") },
                onSettings = { nav.navigate("settings") }
            )
        }
        composable("chat") {
            ChatScreen(onBack = {
                ChatState.closeChat()
                nav.popBackStack()
            })
        }
        composable("group_chat") {
            GroupChatScreen(onBack = {
                ChatState.closeGroup()
                nav.popBackStack()
            })
        }
        composable("settings") {
            SettingsScreen(
                onBack = { nav.popBackStack() },
                onLogout = {
                    nav.navigate("setup") {
                        popUpTo(0) { inclusive = true }
                    }
                }
            )
        }
    }
}
