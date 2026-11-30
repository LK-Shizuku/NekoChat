package com.example.securechat

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

enum class ConnState { DISCONNECTED, CONNECTING, CONNECTED, REGISTERED }

data class Contact(
    val userId: String,
    val nickname: String,
    val publicKey: String,
    val online: Boolean,
)

data class GroupMember(val userId: String, val nickname: String, val publicKey: String)

data class Group(
    val groupId: String,
    val name: String,
    val ownerId: String,
    val members: List<GroupMember>,
) {
    fun isOwner(myId: String) = ownerId == myId
}

data class UpdateInfo(val version: String, val url: String)

/**
 * Single source of truth for the UI. Bridges [ChatService] and [ChatDb] into
 * Compose-observable state. Database and crypto work is dispatched to a
 * background thread; UI state is always updated on the main thread.
 */
object ChatState : ChatService.Listener {

    var connState by mutableStateOf(ConnState.DISCONNECTED); private set
    var error by mutableStateOf<String?>(null); private set
    var contacts by mutableStateOf<List<Contact>>(emptyList()); private set
    var onlineUsers by mutableStateOf<List<Contact>>(emptyList()); private set
    var chattedContacts by mutableStateOf<List<Contact>>(emptyList()); private set
    var groups by mutableStateOf<List<Group>>(emptyList()); private set
    var currentPeer by mutableStateOf<Contact?>(null); private set
    var currentGroup by mutableStateOf<Group?>(null); private set
    var messages by mutableStateOf<List<ChatMessage>>(emptyList()); private set
    var groupMessages by mutableStateOf<List<ChatMessage>>(emptyList()); private set
    var unreadPeers by mutableStateOf<Map<String, Int>>(emptyMap()); private set
    var unreadGroups by mutableStateOf<Map<String, Int>>(emptyMap()); private set
    var myNickname by mutableStateOf<String?>(null); private set
    var myId by mutableStateOf(""); private set
    var updateInfo by mutableStateOf<UpdateInfo?>(null); private set

    @Volatile
    var isForeground = true

    private var appContext: Context? = null
    private var myPriv: ByteArray? = null
    private var myPubB64: String = ""
    private var pendingNickname: String = ""
    private val sharedKeys = mutableMapOf<String, ByteArray>()
    private var db: ChatDb? = null

    private val dbExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        ChatService.addListener(this)
    }

    private fun onDb(block: () -> Unit) {
        dbExecutor.execute(block)
    }

    private fun onMain(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun init(context: Context) {
        val app = context.applicationContext
        if (db == null) db = ChatDb(app)
        if (myPriv == null) {
            val (priv, pub) = Prefs.loadOrCreateKeys(app)
            myPriv = priv
            myPubB64 = Crypto.b64e(pub)
        }
        appContext = app
        myId = Prefs.userId(app) ?: ""
        myNickname = Prefs.nickname(app)
    }

    fun connect(context: Context, nickname: String) {
        try {
            init(context)
            error = null
            pendingNickname = nickname.trim()
            connState = ConnState.CONNECTING
            ChatService.connect(Prefs.server(context))
            appContext?.let { PushService.start(it) }
        } catch (e: Exception) {
            error = e.message ?: "初始化失败"
            connState = ConnState.DISCONNECTED
        }
    }

    fun ensureConnected(context: Context) {
        if (connState == ConnState.DISCONNECTED) {
            val nick = Prefs.nickname(context)
            if (!nick.isNullOrBlank()) connect(context, nick)
        }
    }

    fun changeNickname(context: Context, newNickname: String) {
        val app = context.applicationContext
        val n = newNickname.trim()
        if (n.isEmpty()) {
            error = "昵称不能为空"
            return
        }
        init(app)
        pendingNickname = n
        Prefs.saveNickname(app, n)
        myNickname = n
        if (connState == ConnState.CONNECTED || connState == ConnState.REGISTERED) {
            ChatService.send(
                JSONObject()
                    .put("type", "register")
                    .put("nickname", n)
                    .put("publicKey", myPubB64)
            )
        }
    }

    fun logout(context: Context) {
        val app = context.applicationContext
        Prefs.clearIdentity(app)
        ChatService.disconnect()
        connState = ConnState.DISCONNECTED
        myId = ""
        myNickname = null
        error = null
        contacts = emptyList()
        onlineUsers = emptyList()
        chattedContacts = emptyList()
        groups = emptyList()
        unreadPeers = emptyMap()
        unreadGroups = emptyMap()
        updateInfo = null
        PushService.stop(app)
    }

    fun search(query: String) {
        ChatService.send(JSONObject().put("type", "search").put("query", query.trim()))
    }

    fun listOnline() {
        ChatService.send(JSONObject().put("type", "list_online"))
    }

    fun listGroups() {
        ChatService.send(JSONObject().put("type", "list_groups"))
    }

    fun checkUpdate() {
        val app = appContext ?: return
        onDb {
            val version = try {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            } catch (e: Exception) {
                "1.0"
            }
            ChatService.send(JSONObject().put("type", "check_update").put("version", version))
        }
    }

    fun dismissUpdate() {
        updateInfo = null
    }

    fun createGroup(context: Context, name: String, memberIds: List<String>) {
        init(context)
        ChatService.send(
            JSONObject()
                .put("type", "create_group")
                .put("name", name)
                .put("members", JSONArray(memberIds))
        )
    }

    // ---- 1:1 chat ----

    fun openChat(context: Context, peer: Contact) {
        try {
            init(context)
            currentPeer = peer
            currentGroup = null
            sharedKeyForPeer(peer)
            unreadPeers = unreadPeers - peer.userId
            onDb { db?.upsertContact(peer.userId, peer.nickname, peer.publicKey) }
            onDb {
                val msgs = db?.list(peer.userId) ?: emptyList()
                onMain { messages = msgs }
            }
        } catch (e: Exception) {
            error = e.message ?: "打开会话失败"
        }
    }

    fun closeChat() {
        currentPeer = null
        messages = emptyList()
    }

    fun sendMessage(text: String) {
        val peer = currentPeer ?: return
        val key = sharedKeyForPeer(peer)
        val aad = "$myId|${peer.userId}".toByteArray(Charsets.UTF_8)
        val (nonce, ct) = Crypto.encrypt(key, text.toByteArray(Charsets.UTF_8), aad)
        ChatService.send(
            JSONObject()
                .put("type", "message")
                .put("to", peer.userId)
                .put("nonce", Crypto.b64e(nonce))
                .put("ciphertext", Crypto.b64e(ct))
        )
        val now = System.currentTimeMillis()
        onDb { db?.insert(peer.userId, text, true, now) }
        messages = messages + ChatMessage(text, true, now)
    }

    private fun sharedKeyForPeer(peer: Contact): ByteArray {
        sharedKeys[peer.userId]?.let { return it }
        val priv = myPriv ?: throw IllegalStateException("密钥尚未初始化")
        val key = Crypto.deriveSharedKey(priv, Crypto.b64d(peer.publicKey))
        sharedKeys[peer.userId] = key
        return key
    }

    // ---- group chat ----

    fun openGroup(context: Context, group: Group) {
        try {
            init(context)
            currentGroup = group
            currentPeer = null
            unreadGroups = unreadGroups - group.groupId
            onDb {
                val msgs = db?.list(group.groupId) ?: emptyList()
                onMain { groupMessages = msgs }
            }
        } catch (e: Exception) {
            error = e.message ?: "打开群聊失败"
        }
    }

    fun closeGroup() {
        currentGroup = null
        groupMessages = emptyList()
    }

    fun sendGroupMessage(text: String) {
        val group = currentGroup ?: return
        val priv = myPriv ?: return
        val recipients = JSONArray()
        for (m in group.members) {
            if (m.userId == myId) continue
            val key = sharedKeys[m.userId]
                ?: Crypto.deriveSharedKey(priv, Crypto.b64d(m.publicKey))
                    .also { sharedKeys[m.userId] = it }
            val aad = groupAad(group.groupId, myId, m.userId)
            val (nonce, ct) = Crypto.encrypt(key, text.toByteArray(Charsets.UTF_8), aad)
            recipients.put(
                JSONObject()
                    .put("to", m.userId)
                    .put("nonce", Crypto.b64e(nonce))
                    .put("ciphertext", Crypto.b64e(ct))
            )
        }
        ChatService.send(
            JSONObject()
                .put("type", "group_message")
                .put("groupId", group.groupId)
                .put("recipients", recipients)
        )
        val now = System.currentTimeMillis()
        onDb { db?.insert(group.groupId, text, true, now) }
        groupMessages = groupMessages + ChatMessage(text, true, now)
    }

    fun addMembers(userIds: List<String>) {
        val g = currentGroup ?: return
        ChatService.send(
            JSONObject().put("type", "add_members").put("groupId", g.groupId).put("members", JSONArray(userIds))
        )
    }

    fun kickMember(userId: String) {
        val g = currentGroup ?: return
        ChatService.send(
            JSONObject().put("type", "kick_member").put("groupId", g.groupId).put("userId", userId)
        )
    }

    fun transferOwner(userId: String) {
        val g = currentGroup ?: return
        ChatService.send(
            JSONObject()
                .put("type", "transfer_owner")
                .put("groupId", g.groupId)
                .put("newOwnerId", userId)
        )
    }

    fun dissolveGroup() {
        val g = currentGroup ?: return
        ChatService.send(JSONObject().put("type", "dissolve_group").put("groupId", g.groupId))
    }

    private fun groupAad(groupId: String, senderId: String, recipientId: String): ByteArray =
        "g:$groupId:$senderId:$recipientId".toByteArray(Charsets.UTF_8)

    private fun refreshContacts() {
        onDb {
            val base = db?.listContacts() ?: emptyList()
            onMain {
                val onlineIds = onlineUsers.map { it.userId }.toSet()
                chattedContacts = base.map { it.copy(online = it.userId in onlineIds) }
            }
        }
    }

    // ---- ChatService.Listener (main thread) ----

    override fun onConnected() {
        connState = ConnState.CONNECTED
        ChatService.send(
            JSONObject()
                .put("type", "register")
                .put("nickname", pendingNickname)
                .put("publicKey", myPubB64)
        )
    }

    override fun onMessage(obj: JSONObject) {
        when (obj.optString("type")) {
            "registered" -> {
                myId = obj.getString("userId")
                myNickname = obj.getString("nickname")
                val app = appContext
                if (app != null) {
                    Prefs.saveIdentity(app, myId, myNickname ?: "", Prefs.server(app))
                }
                connState = ConnState.REGISTERED
                listGroups()
                listOnline()
                checkUpdate()
            }
            "search_result" -> {
                val arr = obj.optJSONArray("results") ?: return
                val list = ArrayList<Contact>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("userId")
                    if (id == myId) continue
                    list.add(Contact(id, o.getString("nickname"), o.getString("publicKey"), o.optBoolean("online")))
                }
                contacts = list
            }
            "online_users" -> {
                val arr = obj.optJSONArray("users") ?: return
                val list = ArrayList<Contact>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("userId")
                    if (id == myId) continue
                    list.add(Contact(id, o.getString("nickname"), o.getString("publicKey"), o.optBoolean("online")))
                }
                onlineUsers = list
                refreshContacts()
            }
            "groups_result" -> {
                val arr = obj.optJSONArray("groups") ?: return
                val list = ArrayList<Group>()
                for (i in 0 until arr.length()) list.add(parseGroup(arr.getJSONObject(i)))
                groups = list
            }
            "group_created" -> {
                val g = parseGroup(obj.getJSONObject("group"))
                groups = groups + g
            }
            "group_updated" -> {
                val g = parseGroup(obj.getJSONObject("group"))
                groups = groups.map { if (it.groupId == g.groupId) g else it }
                if (currentGroup?.groupId == g.groupId) currentGroup = g
            }
            "group_removed" -> {
                val gid = obj.optString("groupId")
                groups = groups.filter { it.groupId != gid }
                unreadGroups = unreadGroups - gid
                onDb { db?.deleteMessages(gid) }
                if (currentGroup?.groupId == gid) {
                    currentGroup = null
                    groupMessages = emptyList()
                }
            }
            "update" -> {
                updateInfo = UpdateInfo(obj.optString("version"), obj.optString("url"))
            }
            "message" -> handleIncoming(obj)
            "group_message" -> handleGroupIncoming(obj)
            "error" -> error = obj.optString("message")
        }
    }

    private fun parseGroup(o: JSONObject): Group {
        val arr = o.optJSONArray("members") ?: JSONArray()
        val members = ArrayList<GroupMember>()
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i)
            members.add(GroupMember(m.getString("userId"), m.getString("nickname"), m.getString("publicKey")))
        }
        return Group(o.getString("groupId"), o.getString("name"), o.getString("ownerId"), members)
    }

    private fun handleIncoming(obj: JSONObject) {
        val from = obj.optString("from")
        val fromNick = obj.optString("fromNickname")
        val fromPub = obj.optString("fromPublicKey")
        val priv = myPriv ?: return
        var key = sharedKeys[from]
        if (key == null && fromPub.isNotEmpty()) {
            key = Crypto.deriveSharedKey(priv, Crypto.b64d(fromPub))
            sharedKeys[from] = key
        }
        val k = key ?: return
        val aad = "$from|$myId".toByteArray(Charsets.UTF_8)
        val text = try {
            String(
                Crypto.decrypt(k, Crypto.b64d(obj.getString("nonce")), Crypto.b64d(obj.getString("ciphertext")), aad),
                Charsets.UTF_8
            )
        } catch (e: Exception) {
            return
        }
        val now = System.currentTimeMillis()
        onDb { db?.insert(from, text, false, now) }
        if (fromPub.isNotEmpty()) {
            onDb { db?.upsertContact(from, fromNick.ifEmpty { from }, fromPub) }
        }
        val app = appContext
        val viewing = currentPeer?.userId == from
        if (app != null && !(isForeground && viewing)) {
            PushService.notifyMessage(app, fromNick.ifEmpty { "新消息" }, text)
        }
        if (viewing) {
            messages = messages + ChatMessage(text, false, now)
        } else {
            unreadPeers = unreadPeers + (from to ((unreadPeers[from] ?: 0) + 1))
        }
    }

    private fun handleGroupIncoming(obj: JSONObject) {
        val groupId = obj.optString("groupId")
        val from = obj.optString("from")
        val fromNick = obj.optString("fromNickname")
        val fromPub = obj.optString("fromPublicKey")
        val priv = myPriv ?: return
        var key = sharedKeys[from]
        if (key == null && fromPub.isNotEmpty()) {
            key = Crypto.deriveSharedKey(priv, Crypto.b64d(fromPub))
            sharedKeys[from] = key
        }
        val k = key ?: return
        val aad = groupAad(groupId, from, myId)
        val text = try {
            String(
                Crypto.decrypt(k, Crypto.b64d(obj.getString("nonce")), Crypto.b64d(obj.getString("ciphertext")), aad),
                Charsets.UTF_8
            )
        } catch (e: Exception) {
            return
        }
        val now = System.currentTimeMillis()
        val sender = fromNick.ifEmpty { from }
        onDb { db?.insert(groupId, text, false, now, sender) }
        val app = appContext
        val viewing = currentGroup?.groupId == groupId
        if (app != null && !(isForeground && viewing)) {
            val groupName = groups.firstOrNull { it.groupId == groupId }?.name ?: "群聊"
            PushService.notifyMessage(app, "$groupName · $sender", text)
        }
        if (viewing) {
            groupMessages = groupMessages + ChatMessage(text, false, now, sender)
        } else {
            unreadGroups = unreadGroups + (groupId to ((unreadGroups[groupId] ?: 0) + 1))
        }
    }

    override fun onClosed(code: Int, reason: String) {
        connState = ConnState.DISCONNECTED
    }

    override fun onFailure(t: Throwable) {
        connState = ConnState.DISCONNECTED
        error = t.message ?: "连接失败"
    }
}
