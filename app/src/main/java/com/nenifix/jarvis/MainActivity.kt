package com.nenifix.jarvis

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

private val Cyan = Color(0xFF55C7FF)
private val Night = Color(0xFF050B14)
private val Panel = Color(0xFF0D1928)
private val Muted = Color(0xFF9AAFC0)

class MainActivity : ComponentActivity() {
    private var tts: TextToSpeech? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this) {}
        setContent { JarvisApp(this) }
    }
    override fun onDestroy() { tts?.shutdown(); super.onDestroy() }
    fun speak(text: String) { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_reply") }
}

data class ChatMessage(val role: String, val content: String)
enum class Page { CHAT, MEMORY, TOOLS, SETTINGS }

class HistoryDb(context: Context) : SQLiteOpenHelper(context, "jarvis_history.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT NOT NULL, content TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE memories(id INTEGER PRIMARY KEY AUTOINCREMENT, content TEXT NOT NULL, created_at INTEGER NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    fun messages(): List<ChatMessage> {
        val result = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery("SELECT role,content FROM messages ORDER BY id", null).use { c ->
            while (c.moveToNext()) result.add(ChatMessage(c.getString(0), c.getString(1)))
        }
        return result
    }
    fun add(role: String, content: String) {
        writableDatabase.execSQL("INSERT INTO messages(role,content,created_at) VALUES(?,?,?)", arrayOf(role, content, System.currentTimeMillis()))
    }
    fun memories(): List<String> {
        val result = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT content FROM memories ORDER BY id DESC", null).use { c -> while(c.moveToNext()) result.add(c.getString(0)) }
        return result
    }
    fun addMemory(value: String) { writableDatabase.execSQL("INSERT INTO memories(content,created_at) VALUES(?,?)", arrayOf(value, System.currentTimeMillis())) }
    fun clearChat() { writableDatabase.delete("messages", null, null) }
    fun clearMemories() { writableDatabase.delete("memories", null, null) }
}

object SecretStore {
    private const val ALIAS = "nenifix_jarvis_api_key"
    private fun key(): javax.crypto.SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    fun save(context: Context, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray())
        context.getSharedPreferences("jarvis_secure", Context.MODE_PRIVATE).edit()
            .putString("key_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("key_data", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    }
    fun read(context: Context): String {
        return try {
            val p = context.getSharedPreferences("jarvis_secure", Context.MODE_PRIVATE)
            val iv = Base64.decode(p.getString("key_iv", "") ?: "", Base64.NO_WRAP)
            val data = Base64.decode(p.getString("key_data", "") ?: "", Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(data))
        } catch (_: Exception) { "" }
    }
    fun clear(context: Context) { context.getSharedPreferences("jarvis_secure", Context.MODE_PRIVATE).edit().clear().apply() }
}


private suspend fun discoverMcpTools(endpoint: String): List<String> = withContext(Dispatchers.IO) {
    fun post(payload: JSONObject, session: String? = null): Pair<JSONObject, String?> {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"; conn.connectTimeout = 12000; conn.readTimeout = 20000; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            if (session != null) conn.setRequestProperty("MCP-Session-Id", session)
            conn.outputStream.use { it.write(payload.toString().toByteArray()) }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
            if (code !in 200..299) throw IllegalStateException("MCP HTTP $code: ${raw.take(240)}")
            val jsonText = raw.lineSequence().firstOrNull { it.startsWith("data:") }?.removePrefix("data:")?.trim() ?: raw
            return JSONObject(jsonText) to conn.getHeaderField("Mcp-Session-Id")
        } finally { conn.disconnect() }
    }
    val init = JSONObject().put("jsonrpc","2.0").put("id",1).put("method","initialize")
        .put("params", JSONObject().put("protocolVersion","2024-11-05").put("capabilities",JSONObject())
            .put("clientInfo",JSONObject().put("name","NENIFIX JARVIS").put("version","0.2.0")))
    val (initialized, session) = post(init)
    if (initialized.has("error")) throw IllegalStateException(initialized.getJSONObject("error").optString("message","MCP initialize failed"))
    val notification = JSONObject().put("jsonrpc","2.0").put("method","notifications/initialized")
    try { post(notification, session) } catch (_: Exception) { }
    val (listed, _) = post(JSONObject().put("jsonrpc","2.0").put("id",2).put("method","tools/list").put("params",JSONObject()), session)
    if (listed.has("error")) throw IllegalStateException(listed.getJSONObject("error").optString("message","MCP tools/list failed"))
    val tools = listed.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
    (0 until tools.length()).mapNotNull { i -> tools.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() } }
}
\nprivate suspend fun askOpenRouter(apiKey: String, model: String, history: List<ChatMessage>, prompt: String, memories: List<String>): String = withContext(Dispatchers.IO) {
    val conn = (URL("https://openrouter.ai/api/v1/chat/completions").openConnection() as HttpURLConnection)
    try {
        conn.requestMethod = "POST"; conn.connectTimeout = 20000; conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("HTTP-Referer", "https://nenifix.com")
        conn.setRequestProperty("X-Title", "NENIFIX JARVIS Android")
        val memoryContext = if (memories.isEmpty()) "" else "\nUser-approved long-term memory:\n" + memories.take(30).joinToString("\n- ", prefix = "- ")
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "You are JARVIS, a precise, helpful personal assistant running in the user's Android phone. Be clear about actions you cannot perform. Never claim to have performed a phone action unless the Android app confirms it." + memoryContext))
        history.takeLast(24).forEach { messages.put(JSONObject().put("role", it.role).put("content", it.content)) }
        messages.put(JSONObject().put("role", "user").put("content", prompt))
        val body = JSONObject().put("model", model).put("messages", messages).put("temperature", 0.6)
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val raw = stream.bufferedReader().use { it.readText() }
        if (code !in 200..299) throw IllegalStateException("Provider error $code: " + (try { JSONObject(raw).optString("error") } catch (_: Exception) { raw.take(300) }))
        JSONObject(raw).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
    } finally { conn.disconnect() }
}

@Composable
private fun JarvisApp(activity: MainActivity) {
    val context = activity
    val db = remember { HistoryDb(context) }
    var page by remember { mutableStateOf(Page.CHAT) }
    var messages by remember { mutableStateOf(db.messages()) }
    var memories by remember { mutableStateOf(db.memories()) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("LOCAL MODE · READY") }
    var apiKey by remember { mutableStateOf(SecretStore.read(context)) }
    var model by remember { mutableStateOf(context.getSharedPreferences("jarvis", 0).getString("model", "openai/gpt-4o-mini") ?: "openai/gpt-4o-mini") }
    var mcpUrl by remember { mutableStateOf(context.getSharedPreferences("jarvis", 0).getString("mcp_url", "") ?: "") }
    var mcpStatus by remember { mutableStateOf("Not connected") }\n    var mcpTools by remember { mutableStateOf(emptyList<String>()) }
    val scope = rememberCoroutineScope()
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!spoken.isNullOrBlank()) input = spoken
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Cyan, background = Night, surface = Panel, onSurface = Color.White)) {
        Scaffold(containerColor = Night, bottomBar = {
            NavigationBar(containerColor = Panel) {
                listOf(Page.CHAT to "Chat", Page.MEMORY to "Memory", Page.TOOLS to "Phone", Page.SETTINGS to "Settings").forEach { (p, label) ->
                    NavigationBarItem(selected = page == p, onClick = { page = p }, icon = { Text(when(p){Page.CHAT->"◉";Page.MEMORY->"▤";Page.TOOLS->"⌘";Page.SETTINGS->"⚙"}) }, label = { Text(label) }, colors = NavigationBarItemDefaults.colors(selectedIconColor = Cyan, selectedTextColor = Cyan, indicatorColor = Color(0xFF15324A)))
                }
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("NENIFIX", color = Cyan, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                        Text("J A R V I S   /   PERSONAL AI", color = Muted, fontSize = 9.sp, letterSpacing = 1.4.sp)
                    }
                    Text(if (apiKey.isBlank()) "OFFLINE" else "AI READY", color = if(apiKey.isBlank()) Muted else Cyan, fontSize = 10.sp)
                }
                when (page) {
                    Page.CHAT -> {
                        Text(status, color = Muted, fontSize = 10.sp, letterSpacing = 1.sp)
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (messages.isEmpty()) item { WelcomePanel() }
                            items(messages) { m ->
                                Column(Modifier.fillMaxWidth(), horizontalAlignment = if(m.role=="user") Alignment.End else Alignment.Start) {
                                    Text(if(m.role=="user") "YOU" else "JARVIS", color = Cyan, fontSize = 9.sp, letterSpacing = 1.sp)
                                    Surface(color = if(m.role=="user") Color(0xFF12324A) else Panel, shape = RoundedCornerShape(14.dp)) {
                                        Text(m.content, Modifier.padding(13.dp), color = Color.White, fontSize = 14.sp)
                                    }
                                }
                            }
                            if (busy) item { Text("JARVIS IS THINKING…", color = Cyan, fontSize = 11.sp) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f), placeholder = { Text("Ask JARVIS…") }, maxLines = 4)
                            IconButton(onClick = {
                                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM); putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to JARVIS") }
                                try { speech.launch(intent) } catch (_: Exception) { status = "Speech recognition unavailable" }
                            }) { Text("🎙") }
                            IconButton(enabled = !busy && input.isNotBlank(), onClick = {
                                val prompt = input.trim(); input = ""
                                val old = messages
                                messages = old + ChatMessage("user", prompt); db.add("user", prompt)
                                if (apiKey.isBlank()) {
                                    val reply = "AI provider is not configured. Open Settings and add your OpenRouter API key. Your conversation is saved on this device."
                                    messages = messages + ChatMessage("assistant", reply); db.add("assistant", reply)
                                } else {
                                    busy = true; status = "SECURE REQUEST · OPENROUTER"
                                    scope.launch {
                                        try {
                                            val reply = askOpenRouter(apiKey, model, old, prompt, memories)
                                            messages = messages + ChatMessage("assistant", reply); db.add("assistant", reply)
                                            activity.speak(reply)
                                            status = "CONNECTED · READY"
                                        } catch (e: Exception) {
                                            val error = "Request failed: " + (e.message ?: "unknown error")
                                            messages = messages + ChatMessage("assistant", error); db.add("assistant", error); status = "REQUEST ERROR"
                                        } finally { busy = false }
                                    }
                                }
                            }) { Text("➤", color = Cyan) }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { db.clearChat(); messages = emptyList() }) { Text("Clear conversation", color = Muted, fontSize = 11.sp) }
                        }
                    }
                    Page.MEMORY -> {
                        Text("LONG-TERM MEMORY", color = Cyan, fontSize = 12.sp, letterSpacing = 1.5.sp)
                        Text("Stored locally on this device. Add only information you want JARVIS to retain.", color = Muted, fontSize = 12.sp)
                        var memoryInput by remember { mutableStateOf("") }
                        OutlinedTextField(value = memoryInput, onValueChange = { memoryInput = it }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp), label = { Text("Memory note") })
                        Button(onClick = { if(memoryInput.isNotBlank()) { db.addMemory(memoryInput.trim()); memories = db.memories(); memoryInput = "" } }, modifier = Modifier.padding(top = 8.dp)) { Text("Save memory") }
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 12.dp)) {
                            items(memories) { note -> Surface(Modifier.fillMaxWidth().padding(vertical = 4.dp), color = Panel, shape = RoundedCornerShape(10.dp)) { Text(note, Modifier.padding(12.dp)) } }
                        }
                        TextButton(onClick = { db.clearMemories(); memories = emptyList() }) { Text("Delete all memories", color = Color(0xFFFF9B9B)) }
                    }
                    Page.TOOLS -> {
                        Text("PHONE CONTROL", color = Cyan, fontSize = 12.sp, letterSpacing = 1.5.sp)
                        Text("Actions open Android's native app or confirmation screen. JARVIS does not silently send messages or place calls.", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(14.dp))
                        PhoneAction("Open dialler", "Launch the phone dialler") { context.startActivity(Intent(Intent.ACTION_DIAL)) }
                        PhoneAction("Compose SMS", "Opens a new message for you to review") { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("smsto:"))) }
                        PhoneAction("Open browser", "Launches the default browser") { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))) }
                        PhoneAction("Wi-Fi settings", "Open Android network settings") { context.startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) }
                        PhoneAction("App settings", "Manage JARVIS permissions") { context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:"+context.packageName))) }
                        Spacer(Modifier.height(18.dp))
                        Text("MCP CONNECTION", color = Cyan, fontSize = 12.sp)
                        Text("Endpoint saved for the next MCP transport integration. Only connect to servers you trust.", color = Muted, fontSize = 12.sp)
                        OutlinedTextField(value = mcpUrl, onValueChange = { mcpUrl = it }, modifier = Modifier.fillMaxWidth().padding(top=8.dp), label = { Text("MCP server URL") }, singleLine = true)
                        Button(onClick = {
                            context.getSharedPreferences("jarvis",0).edit().putString("mcp_url",mcpUrl.trim()).apply()
                            if (!mcpUrl.startsWith("https://")) { mcpStatus = "Enter a valid HTTPS MCP endpoint" }
                            else { scope.launch {
                                mcpStatus = "Connecting and discovering tools…"
                                try { mcpTools = discoverMcpTools(mcpUrl.trim()); mcpStatus = "Connected · ${mcpTools.size} tools discovered" }
                                catch (e: Exception) { mcpStatus = "MCP error: ${e.message ?: "connection failed"}" }
                            } }
                        }, modifier = Modifier.padding(top=8.dp)) { Text("Connect and discover tools") }
                        Text(mcpStatus, color = Muted, fontSize = 11.sp)
                        mcpTools.forEach { Text("•  " + it, color = Color.White, fontSize = 12.sp, modifier = Modifier.padding(top=5.dp)) }
                        Text("Tool execution is not enabled in this build. Discovery does not grant a server permission to act on your phone.", color = Muted, fontSize = 10.sp, modifier = Modifier.padding(top=8.dp))
                    }
                    Page.SETTINGS -> {
                        Text("AI PROVIDER", color = Cyan, fontSize = 12.sp, letterSpacing = 1.5.sp)
                        Text("OpenRouter · OpenAI-compatible API", color = Muted, fontSize = 12.sp)
                        var keyDraft by remember(apiKey) { mutableStateOf(apiKey) }
                        OutlinedTextField(value = keyDraft, onValueChange = { keyDraft = it }, modifier = Modifier.fillMaxWidth().padding(top=12.dp), label = { Text("OpenRouter API key") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                        OutlinedTextField(value = model, onValueChange = { model = it }, modifier = Modifier.fillMaxWidth().padding(top=8.dp), label = { Text("Model ID") }, singleLine = true)
                        Button(onClick = { apiKey = keyDraft.trim(); if(apiKey.isBlank()) SecretStore.clear(context) else SecretStore.save(context, apiKey); context.getSharedPreferences("jarvis",0).edit().putString("model",model.trim()).apply(); status = "SETTINGS SAVED" }, modifier = Modifier.fillMaxWidth().padding(top=10.dp)) { Text("Save provider settings") }
                        Text("The API key is encrypted with Android Keystore and stays on this device. Requests go directly to OpenRouter.", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top=8.dp))
                        HorizontalDivider(Modifier.padding(vertical=18.dp), color = Color(0xFF243447))
                        Text("APP & PRIVACY", color = Cyan, fontSize = 12.sp, letterSpacing = 1.5.sp)
                        Text("Conversation history and memory are stored in the app's private local database. Clear them from their respective screens. No account or analytics service is included.", color = Muted, fontSize = 12.sp)
                        Text("Build 0.2.0 · Unsigned debug", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top=12.dp))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("DEVELOPED BY NENIFIX BRAND ENGINEERING", color = Color(0xFF66839A), fontSize = 9.sp, letterSpacing = 1.sp, modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom=5.dp))
            }
        }
    }
}

@Composable
private fun WelcomePanel() {
    Column(Modifier.fillMaxWidth().padding(top=45.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(116.dp).background(Color(0xFF102B43), CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(78.dp).background(Color(0xFF16476A), CircleShape), contentAlignment = Alignment.Center) { Text("J", color = Cyan, fontSize = 54.sp, fontWeight = FontWeight.Light) }
        }
        Spacer(Modifier.height(22.dp))
        Text("JARVIS ONLINE", color = Cyan, fontSize = 12.sp, letterSpacing = 2.sp)
        Text("Your assistant. Your device. Your control.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top=8.dp))
        Text("Configure your AI provider in Settings to begin.", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top=6.dp))
    }
}

@Composable
private fun PhoneAction(title: String, detail: String, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(vertical=4.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.padding(14.dp)) {
            Text(title, color = Color.White, fontWeight = FontWeight.Medium)
            Text(detail, color = Muted, fontSize = 11.sp)
        }
    }
}
