package org.un1box.android

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Canvas
import org.jivesoftware.smack.AbstractXMPPConnection
import org.jivesoftware.smack.ConnectionConfiguration
import org.jivesoftware.smack.ConnectionListener
import org.jivesoftware.smack.XMPPConnection
import org.jivesoftware.smack.chat2.Chat
import org.jivesoftware.smack.chat2.ChatManager
import org.jivesoftware.smack.MessageListener
import org.jivesoftware.smack.chat2.IncomingChatMessageListener
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration
import org.jivesoftware.smackx.iqregister.AccountManager
import org.jivesoftware.smackx.muc.MultiUserChat
import org.jivesoftware.smackx.muc.MultiUserChatManager
import org.jivesoftware.smackx.vcardtemp.VCardManager
import org.jivesoftware.smack.roster.Roster
import org.jxmpp.jid.EntityBareJid
import org.jxmpp.jid.impl.JidCreate
import org.jxmpp.jid.parts.Resourcepart
import org.jxmpp.jid.parts.Localpart
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class XmppChatMessage(val from: String, val body: String, val outgoing: Boolean, val chatId: String = "")
data class XmppContact(val jid: String, val name: String, val avatar: ByteArray? = null)

/**
 * Encrypts/decrypts the remembered XMPP password using a key that never leaves the
 * Android Keystore (AES-256, GCM). Only the ciphertext (IV + ciphertext) is stored
 * in SharedPreferences, so the plaintext password is never persisted on disk.
 */
object XmppCrypto {
    private const val KEY_ALIAS = "xmpp_remembered_password"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        ks.getKey(KEY_ALIAS, null)?.let { return it as SecretKey }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return kg.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decrypt(blob: String): String? {
        if (blob.isEmpty()) return ""
        return runCatching {
            val combined = Base64.decode(blob, Base64.NO_WRAP)
            if (combined.size <= IV_LENGTH) return@runCatching null
            val iv = combined.copyOfRange(0, IV_LENGTH)
            val ct = combined.copyOfRange(IV_LENGTH, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }
}

class XmppSession(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var connection: AbstractXMPPConnection? = null
    @Volatile private var chatManager: ChatManager? = null
    @Volatile private var muc: MultiUserChat? = null
    @Volatile private var mucRoom: String = ""
    @Volatile private var mucNick: String = ""
    @Volatile private var mucMessageListener: MessageListener? = null
    var joinedRoom by mutableStateOf("")

    // Saved for reconnect.
    private var savedJid: String = ""
    private var savedPassword: String = ""
    private var savedHost: String = ""
    private var savedPort: Int = 5222
    private var savedRegister: Boolean = false
    @Volatile private var manualDisconnect: Boolean = false
    private var reconnectAttempts: Int = 0
    private val maxReconnectAttempts = 5

    val messages = mutableStateListOf<XmppChatMessage>()
    val contacts = mutableStateListOf<XmppContact>()
    var status by mutableStateOf("disconnected") // disconnected|connecting|registering|connected|reconnecting
    var error by mutableStateOf("")
    var connectedJid by mutableStateOf("")

    private val incomingListener = IncomingChatMessageListener { from, message, _ ->
        val body = message.body ?: return@IncomingChatMessageListener
        mainHandler.post {
            messages.add(XmppChatMessage(from.toString(), body, false, from.toString()))
        }
    }

    private val connectionListener = object : ConnectionListener {
        override fun connected(connection: XMPPConnection) {}
        override fun authenticated(connection: XMPPConnection, resumed: Boolean) {}
        override fun connectionClosed() {
            runCatching { mucMessageListener?.let { muc?.removeMessageListener(it) } }
            runCatching { muc?.leave() }
            muc = null; mucRoom = ""; mucNick = ""; mucMessageListener = null
            mainHandler.post {
                joinedRoom = ""
                if (!manualDisconnect && status == "connected") {
                    status = "reconnecting"
                    scheduleReconnect()
                } else if (manualDisconnect) {
                    status = "disconnected"
                }
            }
        }
        override fun connectionClosedOnError(e: Exception) {
            runCatching { mucMessageListener?.let { muc?.removeMessageListener(it) } }
            runCatching { muc?.leave() }
            muc = null; mucRoom = ""; mucNick = ""; mucMessageListener = null
            mainHandler.post {
                joinedRoom = ""
                error = e.message ?: "Connection lost"
                if (!manualDisconnect) {
                    status = "reconnecting"
                    scheduleReconnect()
                }
            }
        }
    }

    fun connect(jid: String, password: String, host: String, port: Int, register: Boolean) {
        savedJid = jid.trim(); savedPassword = password; savedHost = host.trim()
        savedPort = if (port > 0) port else 5222; savedRegister = register
        manualDisconnect = false; reconnectAttempts = 0
        mainHandler.post { status = if (reconnectAttempts > 0) "reconnecting" else "connecting"; error = "" }
        doConnect(savedJid, savedPassword, savedHost, savedPort, savedRegister)
    }

    private fun doConnect(jid: String, password: String, host: String, port: Int, register: Boolean) {
        Thread {
            try {
                val parts = jid.split("@")
                val username = parts.getOrElse(0) { "" }
                val domain = parts.getOrElse(1) { "" }
                if (username.isEmpty() || domain.isEmpty()) throw IllegalArgumentException("JID must be user@server")
                val cfgBuilder = XMPPTCPConnectionConfiguration.builder()
                    .setXmppDomain(domain)
                    .setUsernameAndPassword(username, password)
                if (host.isNotBlank()) cfgBuilder.setHost(host)
                cfgBuilder.setPort(port)
                cfgBuilder.setConnectTimeout(30000)
                cfgBuilder.setSecurityMode(ConnectionConfiguration.SecurityMode.required)
                val config = cfgBuilder.build()
                val conn = XMPPTCPConnection(config)
                conn.addConnectionListener(connectionListener)
                conn.connect()
                if (register) {
                    mainHandler.post { status = "registering" }
                    val am = AccountManager.getInstance(conn)
                    // Do not allow account creation over a non-TLS connection.
                    try {
                        am.createAccount(Localpart.from(username), password)
                        savedRegister = false
                    } catch (e: Exception) {
                        // Account may already exist; proceed to login.
                        val msg = e.message ?: ""
                        if (!msg.contains("conflict", ignoreCase = true) && !msg.contains("exists", ignoreCase = true)) {
                            throw e
                        }
                    }
                }
                conn.login()
                connection = conn
                val cm = ChatManager.getInstanceFor(conn)
                chatManager = cm
                cm.addIncomingListener(incomingListener)
                // Auto-accept incoming subscription requests so contacts can see presence.
                runCatching { Roster.getInstanceFor(conn).subscriptionMode = Roster.SubscriptionMode.accept_all }
                val jidStr = conn.user?.toString() ?: jid
                reconnectAttempts = 0
                savedRegister = false
                mainHandler.post { connectedJid = jidStr; status = "connected"; error = "" }
                refreshContacts()
            } catch (e: Exception) {
                mainHandler.post {
                    status = "disconnected"
                    error = friendlyError(e)
                }
                runCatching { connection?.disconnect() }
                connection = null
                chatManager = null
            }
        }.start()
    }

    private fun scheduleReconnect() {
        if (reconnectAttempts >= maxReconnectAttempts) {
            status = "disconnected"
            error = "Reconnect failed after $maxReconnectAttempts attempts"
            return
        }
        reconnectAttempts++
        val delayMs = (1000L * (1 shl (reconnectAttempts - 1).coerceAtMost(4))).coerceAtMost(16000L)
        mainHandler.postDelayed({
            if (!manualDisconnect && status == "reconnecting") {
                doConnect(savedJid, savedPassword, savedHost, savedPort, savedRegister)
            }
        }, delayMs)
    }

    private fun friendlyError(e: Exception): String {
        val m = e.message ?: e.javaClass.simpleName
        return when {
            m.contains("auth", ignoreCase = true) || m.contains("not-authorized", ignoreCase = true) ->
                "Login failed: check JID and password ($m)"
            m.contains("host", ignoreCase = true) || m.contains("unknown host", ignoreCase = true) ->
                "Cannot reach server: $m"
            m.contains("certificate", ignoreCase = true) || m.contains("TLS", ignoreCase = true) ->
                "TLS/certificate error: $m"
            else -> m
        }
    }

    fun send(peer: String, body: String) {
        val text = body.trim()
        if (text.isEmpty()) return
        val target = peer.trim()
        if (target.isEmpty()) { error = "Enter a recipient JID first"; return }
        if (status != "connected") { error = "Not connected"; return }
        Thread {
            try {
                val conn = connection ?: throw IllegalStateException("Not connected")
                if (muc != null && target == mucRoom) {
                    muc?.sendMessage(text)
                } else {
                    val cm = chatManager ?: ChatManager.getInstanceFor(conn)
                    val jid = JidCreate.entityBareFrom(target) as EntityBareJid
                    val chat = cm.chatWith(jid)
                    chat.send(text)
                }
                mainHandler.post { messages.add(XmppChatMessage(connectedJid, text, true, target)) }
            } catch (e: Exception) {
                mainHandler.post { error = "Send failed: ${e.message ?: e.javaClass.simpleName}" }
            }
        }.start()
    }

    fun addContact(jidStr: String) {
        val target = jidStr.trim()
        if (target.isEmpty()) { error = "Enter a JID first"; return }
        if (!target.contains("@")) { error = "JID must look like user@server"; return }
        if (status != "connected") { error = "Not connected"; return }
        Thread {
            try {
                val conn = connection ?: throw IllegalStateException("Not connected")
                val roster = org.jivesoftware.smack.roster.Roster.getInstanceFor(conn)
                if (!roster.isLoaded()) {
                    roster.reloadAndWait()
                }
                val bare = JidCreate.bareFrom(target)
                roster.preApproveAndCreateEntry(bare, target, null)
                mainHandler.post { error = "Contact added: $target" }
                refreshContacts()
            } catch (e: Exception) {
                mainHandler.post { error = "Add contact failed: ${e.message ?: e.javaClass.simpleName}" }
            }
        }.start()
    }

    fun joinRoom(roomStr: String) {
        val room = roomStr.trim()
        if (room.isEmpty()) { error = "Enter a room JID first"; return }
        if (!room.contains("@")) { error = "Room JID must look like room@conference.server"; return }
        if (status != "connected") { error = "Not connected"; return }
        val nick = connectedJid.substringBefore("@").trim()
        if (nick.isEmpty()) { error = "Cannot derive a nickname from your JID"; return }
        Thread {
            try {
                val conn = connection ?: throw IllegalStateException("Not connected")
                val manager = MultiUserChatManager.getInstanceFor(conn)
                val roomJid = JidCreate.entityBareFrom(room) as org.jxmpp.jid.EntityBareJid
                val chat = manager.getMultiUserChat(roomJid)
                // Clean up any previous room listener before switching rooms.
                mucMessageListener?.let { old -> runCatching { muc?.removeMessageListener(old) } }
                runCatching { muc?.leave() }
                muc = chat
                mucRoom = room
                mucNick = nick
                val listener = MessageListener { msg ->
                    val body = msg.body ?: return@MessageListener
                    val from = msg.from?.toString() ?: room
                    val senderNick = from.substringAfterLast('/', missingDelimiterValue = "")
                    if (senderNick == nick) return@MessageListener
                    mainHandler.post { messages.add(XmppChatMessage(from, body, false, room)) }
                }
                mucMessageListener = listener
                if (!chat.addMessageListener(listener)) {
                    // Listener registration failed; do not leave stale state behind.
                    mucMessageListener = null
                    muc = null; mucRoom = ""; mucNick = ""
                    throw IllegalStateException("Could not attach room message listener")
                }
                chat.join(Resourcepart.from(nick))
                mainHandler.post { joinedRoom = room; error = "Joined $room as $nick" }
            } catch (e: Exception) {
                runCatching { mucMessageListener?.let { muc?.removeMessageListener(it) } }
                runCatching { muc?.leave() }
                muc = null; mucRoom = ""; mucNick = ""; mucMessageListener = null
                mainHandler.post { joinedRoom = ""; error = "Join room failed: ${e.message ?: e.javaClass.simpleName}" }
            }
        }.start()
    }

    fun refreshContacts() {
        Thread {
            try {
                val conn = connection ?: return@Thread
                val roster = org.jivesoftware.smack.roster.Roster.getInstanceFor(conn)
                if (!roster.isLoaded()) roster.reloadAndWait()
                val entries = roster.entries.toList()
                val list = entries.map { e -> XmppContact(e.jid.toString(), (e.name ?: e.jid.toString()), null) }
                mainHandler.post { contacts.clear(); contacts.addAll(list) }
                val vm = VCardManager.getInstanceFor(conn)
                entries.forEach { e ->
                    runCatching {
                        val vcard = vm.loadVCard(e.jid as org.jxmpp.jid.EntityBareJid)
                        val avatar = vcard.avatar
                        if (avatar != null) {
                            mainHandler.post {
                                val idx = contacts.indexOfFirst { it.jid == e.jid.toString() }
                                if (idx >= 0) contacts[idx] = contacts[idx].copy(avatar = avatar)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                mainHandler.post { error = "Contacts load failed: ${e.message ?: e.javaClass.simpleName}" }
            }
        }.start()
    }

    fun leaveRoom() {
        if (muc == null) { error = "Not in a room"; return }
        Thread {
            val left = mucRoom
            runCatching { mucMessageListener?.let { muc?.removeMessageListener(it) } }
            runCatching { muc?.leave() }
            muc = null; mucRoom = ""; mucNick = ""; mucMessageListener = null
            mainHandler.post { joinedRoom = ""; error = "Left $left" }
        }.start()
    }

    fun disconnect() {
        manualDisconnect = true
        Thread {
            runCatching { mucMessageListener?.let { muc?.removeMessageListener(it) } }
            runCatching { muc?.leave() }
            muc = null; mucRoom = ""; mucNick = ""; mucMessageListener = null
            runCatching { chatManager?.removeIncomingListener(incomingListener) }
            runCatching { connection?.disconnect() }
            connection = null; chatManager = null
            mainHandler.post { joinedRoom = ""; contacts.clear(); status = "disconnected"; connectedJid = ""; error = "" }
        }.start()
    }
}

@Composable
fun ChatBubble(m: XmppChatMessage, dark: Boolean = Ios6.isDark()) {
    val outgoing = m.outgoing
    val topColor = if (outgoing) Ios6.ButtonTop else Ios6.cell(dark)
    val bottomColor = if (outgoing) Ios6.ButtonBottom else Ios6.cell(dark)
    val bubbleBrush = Brush.verticalGradient(listOf(topColor, bottomColor))
    val textColor = if (outgoing) Color.White else Ios6.ink(dark)
    val tailColor = if (outgoing) Ios6.ButtonBottom else Ios6.cell(dark)
    val borderColor = if (outgoing) Ios6.ButtonEdge else Ios6.separator(dark)
    Box(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Canvas(
                Modifier
                    .size(12.dp, 10.dp)
                    .align(if (outgoing) Alignment.BottomEnd else Alignment.BottomStart)
                    .offset(x = if (outgoing) 4.dp else (-4).dp, y = 0.dp)
            ) {
                val path = Path().apply {
                    if (outgoing) {
                        moveTo(0f, size.height)
                        lineTo(size.width, size.height)
                        lineTo(size.width, 0f)
                        close()
                    } else {
                        moveTo(size.width, size.height)
                        lineTo(0f, size.height)
                        lineTo(0f, 0f)
                        close()
                    }
                }
                drawPath(path, color = tailColor)
            }
            Box(
                Modifier
                    .align(if (outgoing) Alignment.CenterEnd else Alignment.CenterStart)
                    .shadow(1.dp, RoundedCornerShape(18.dp))
                    .background(bubbleBrush, RoundedCornerShape(18.dp))
                    .border(1.dp, borderColor, RoundedCornerShape(18.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(m.body, color = textColor, fontSize = 16.sp)
            }
    }
}

@Composable
fun ContactAvatar(avatar: ByteArray?, size: androidx.compose.ui.unit.Dp) {
    val bitmap = remember(avatar) { avatar?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    Box(
        Modifier.size(size).clip(CircleShape)
            .background(Ios6.GrayButtonBottom),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(bitmap, contentDescription = null, Modifier.fillMaxSize())
        } else {
            Text("?", color = Ios6.ink(Ios6.isDark()))
        }
    }
}

@Composable
fun MessagingScreen(host: GuestHost) {
    val context = LocalContext.current
    val session = remember { XmppSession(context) }
    DisposableEffect(Unit) { onDispose { session.disconnect() } }
    var jid by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var hostName by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("5222") }
    var register by remember { mutableStateOf(false) }
    var rememberLogin by remember { mutableStateOf(false) }
    var autoTried by remember { mutableStateOf(false) }
    var peer by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var selectedChat by remember { mutableStateOf<String?>(null) }
    var chatInput by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences("xmpp", Context.MODE_PRIVATE)
        val savedJid = prefs.getString("jid", "") ?: ""
        val savedPasswordEnc = prefs.getString("password_enc", "") ?: ""
        val savedPasswordPlain = prefs.getString("password", "") ?: ""
        val savedPassword = when {
            savedPasswordEnc.isNotEmpty() -> XmppCrypto.decrypt(savedPasswordEnc) ?: ""
            savedPasswordPlain.isNotEmpty() -> {
                // Migrate any legacy plaintext password to encrypted storage.
                val enc = XmppCrypto.encrypt(savedPasswordPlain)
                prefs.edit().putString("password_enc", enc).remove("password").apply()
                savedPasswordPlain
            }
            else -> ""
        }
        val savedHost = prefs.getString("host", "") ?: ""
        val savedPort = prefs.getString("port", "5222") ?: "5222"
        val savedRegister = prefs.getBoolean("register", false)
        if (prefs.getBoolean("remember", false)) {
            rememberLogin = true
            if (savedJid.isNotEmpty()) jid = savedJid
            if (savedPassword.isNotEmpty()) password = savedPassword
            hostName = savedHost
            port = savedPort
            register = savedRegister
            if (savedJid.isNotEmpty() && savedPassword.isNotEmpty() && !autoTried) {
                autoTried = true
                session.connect(savedJid, savedPassword, savedHost, savedPort.toIntOrNull() ?: 5222, savedRegister)
            }
        }
    }
    val listState = rememberLazyListState()
    val dark = Ios6.isDark()

    Ios6Page {
        Ios6NavBar(
            title = "Messages",
            end = if (session.status == "connected") {
                { Ios6BarButton(label = "Disconnect", onClick = { session.disconnect() }) }
            } else null
        )
        if (session.status != "connected") {
            Column(
                Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Ios6FieldLabel("JID (user@server)")
                OutlinedTextField(
                    value = jid, onValueChange = { jid = it },
                    placeholder = { Text("user@server") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Ios6FieldLabel("Password")
                OutlinedTextField(
                    value = password, onValueChange = { password = it },
                    placeholder = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Ios6FieldLabel("Host (optional)")
                        OutlinedTextField(
                            value = hostName, onValueChange = { hostName = it },
                            placeholder = { Text("host") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Column(Modifier.weight(0.5f)) {
                        Ios6FieldLabel("Port")
                        OutlinedTextField(
                            value = port, onValueChange = { port = it },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Ios6Switch(checked = register, onCheckedChange = { register = it })
                    Spacer(Modifier.width(8.dp))
                    Text("Register new account", color = Ios6.ink(dark))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = rememberLogin, onCheckedChange = { rememberLogin = it })
                    Spacer(Modifier.width(8.dp))
                    Text("Remember login", color = Ios6.ink(dark))
                }
                val enabled = session.status !in listOf("connecting", "registering", "reconnecting")
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .alpha(if (enabled) 1f else 0.5f)
                        .ios6Lacquer(RoundedCornerShape(10.dp), Ios6.ButtonTop, Ios6.ButtonBottom, Ios6.ButtonEdge, gloss = 0.7f)
                        .clickable(
                            enabled = enabled,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            val prefs = context.getSharedPreferences("xmpp", Context.MODE_PRIVATE)
                            if (rememberLogin) {
                                val enc = XmppCrypto.encrypt(password)
                                prefs.edit()
                                    .putString("jid", jid).putString("password_enc", enc).remove("password")
                                    .putString("host", hostName).putString("port", port)
                                    .putBoolean("register", register).putBoolean("remember", true).apply()
                            } else {
                                prefs.edit().clear().apply()
                            }
                            session.connect(jid, password, hostName, port.toIntOrNull() ?: 5222, register)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        when (session.status) {
                            "connecting" -> "Connecting…"
                            "registering" -> "Registering…"
                            "reconnecting" -> "Reconnecting…"
                            else -> if (register) "Register & connect" else "Connect"
                        },
                        color = Color.White, fontWeight = FontWeight.Bold
                    )
                }
                if (session.error.isNotEmpty()) {
                    Text(session.error, color = Ios6.DestructiveMid, fontSize = 14.sp)
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
            Text(
                "Connected as ${session.connectedJid}",
                color = Ios6.inkSecondary(dark),
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
            Column(Modifier.padding(horizontal = 12.dp)) {
                Ios6FieldLabel("Recipient JID")
                OutlinedTextField(
                    value = peer, onValueChange = { peer = it },
                    placeholder = { Text("user@server") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
            }
            Row(
                Modifier.padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Ios6BarButton(label = "Chat", onClick = { if (peer.isNotBlank()) selectedChat = peer.trim() })
                Ios6BarButton(label = "Add contact", onClick = { session.addContact(peer) })
                Ios6BarButton(label = "Join group", onClick = { session.joinRoom(peer) })
                if (session.joinedRoom.isNotEmpty()) {
                    Ios6BarButton(label = "Leave room", onClick = { session.leaveRoom() })
                }
            }
            if (session.joinedRoom.isNotEmpty()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { selectedChat = session.joinedRoom }
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Room: ${session.joinedRoom}", color = Ios6.ink(dark), fontWeight = FontWeight.Bold)
                }
            }
            if (session.contacts.isNotEmpty()) {
                Text(
                    "Contacts (tap to chat)",
                    color = Ios6.ink(dark),
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
                Column(Modifier.padding(horizontal = 12.dp)) {
                    session.contacts.forEach { c ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { selectedChat = c.jid; peer = c.jid }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ContactAvatar(c.avatar, 36.dp)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(c.name, color = Ios6.ink(dark))
                                Text(c.jid, color = Ios6.inkSecondary(dark), fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            if (session.error.isNotEmpty()) {
                Text(session.error, color = Ios6.DestructiveMid, fontSize = 14.sp, modifier = Modifier.padding(8.dp))
            }
        }
    }
    if (selectedChat != null) {
        val chatId = selectedChat!!
        androidx.compose.ui.window.Dialog(onDismissRequest = { selectedChat = null }) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Ios6.cell(dark),
                modifier = Modifier.fillMaxWidth().fillMaxHeight(0.85f)
            ) {
                Column(Modifier.fillMaxSize()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Ios6.GrayButtonTop, Ios6.GrayButtonBottom)))
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(chatId, color = Ios6.ink(dark), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Ios6BarButton(label = "Close", onClick = { selectedChat = null })
                    }
                    val msgs = session.messages.filter { it.chatId == chatId }
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp),
                        state = listState
                    ) {
                        items(msgs) { m ->
                            ChatBubble(m, dark)
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Ios6.GrayButtonTop, Ios6.GrayButtonBottom)))
                            .padding(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = chatInput, onValueChange = { chatInput = it },
                            placeholder = { Text("Message") },
                            singleLine = true, modifier = Modifier.weight(1f)
                        )
                        Ios6BarButton(label = "Send", onClick = {
                            session.send(chatId, chatInput)
                            chatInput = ""
                        })
                    }
                    if (session.error.isNotEmpty()) {
                        Text(session.error, color = Ios6.DestructiveMid, fontSize = 14.sp, modifier = Modifier.padding(8.dp))
                    }
                }
            }
        }
    }
}
}
