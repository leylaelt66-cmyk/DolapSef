package com.dolapsef

import android.content.Intent
import android.graphics.*
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import org.json.*
import java.io.*
import java.net.*
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("dolap", MODE_PRIVATE) }
    private val photo by lazy { File(cacheDir, "dolap.jpg") }
    private lateinit var tts: TextToSpeech
    private var products by mutableStateOf("")
    private var recipe by mutableStateOf("")
    private var status by mutableStateOf("Buzdolabının fotoğrafını çek ya da “tara” de.")
    private var busy by mutableStateOf(false)
    private var key by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        key = prefs.getString("key", "")!!
        tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts.language = Locale("tr", "TR") }
        setContent { Screen() }
    }

    override fun onDestroy() { tts.shutdown(); super.onDestroy() }

    private fun say(text: String) { tts.speak(text.take(3900), TextToSpeech.QUEUE_FLUSH, null, "s") }
    private fun tell(text: String) { status = text; say(text) }

    @Composable
    private fun Screen() {
        val camera = rememberLauncherForActivityResult(TakePicture()) { ok -> if (ok) suggest(true) }
        fun scan() {
            if (busy) return
            tts.stop()
            camera.launch(FileProvider.getUriForFile(this, "com.dolapsef.files", photo))
        }
        val mic = rememberLauncherForActivityResult(StartActivityForResult()) { r ->
            val said = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.lowercase(Locale("tr")) ?: return@rememberLauncherForActivityResult
            when {
                "dur" in said || "sus" in said -> tts.stop()
                "tara" in said || "fotoğraf" in said -> scan()
                "oku" in said -> say(recipe.ifEmpty { "Henüz bir tarif yok." })
                "ürün" in said || "neler var" in said -> say(products.ifEmpty { "Henüz tarama yapmadın." })
                "tarif" in said || "başka" in said || "yemek" in said -> suggest(false)
                else -> tell("Anlayamadım. Tara, başka tarif, oku, neler var veya dur diyebilirsin.")
            }
        }
        fun listen() {
            tts.stop()
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            runCatching { mic.launch(i) }.onFailure { status = "Bu cihazda ses tanıma bulunamadı." }
        }

        MaterialTheme(colorScheme = lightColorScheme(
            primary = Color(0xFF1F6B3A), secondaryContainer = Color(0xFFCDEBC5),
            background = Color(0xFFF1F8EC), surfaceVariant = Color.White)) {
            Scaffold(bottomBar = {
                Row(Modifier.navigationBarsPadding().padding(12.dp), Arrangement.spacedBy(8.dp)) {
                    Button({ scan() }, Modifier.weight(1f).height(56.dp), enabled = !busy && key.isNotBlank()) { Text("Dolabı tara") }
                    FilledTonalButton({ listen() }, Modifier.weight(1f).height(56.dp)) { Text("🎤 Konuş") }
                }
            }) { pad ->
                Column(Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
                    Arrangement.spacedBy(12.dp)) {
                    Text("Dolap Şef", fontSize = 34.sp, color = MaterialTheme.colorScheme.primary)
                    Text(status)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    OutlinedTextField(key, { key = it.trim(); prefs.edit().putString("key", key).apply() },
                        Modifier.fillMaxWidth(), label = { Text("Claude API anahtarı") },
                        singleLine = true, visualTransformation = PasswordVisualTransformation())
                    if (products.isNotEmpty()) Card { Text("Dolapta: $products", Modifier.fillMaxWidth().padding(16.dp)) }
                    if (recipe.isNotEmpty()) {
                        Card { Text(recipe, Modifier.fillMaxWidth().padding(16.dp), fontSize = 17.sp) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ say(recipe) }) { Text("Sesli oku") }
                            OutlinedButton({ tts.stop() }) { Text("Durdur") }
                            OutlinedButton({ suggest(false) }, enabled = !busy) { Text("Başka tarif") }
                        }
                    }
                }
            }
        }
    }

    // Son 14 günde verilen tarifler
    private fun history(): JSONArray {
        val all = JSONArray(prefs.getString("history", "[]"))
        val limit = System.currentTimeMillis() - 14L * 24 * 60 * 60 * 1000
        val kept = JSONArray()
        for (i in 0 until all.length()) all.getJSONObject(i).let { if (it.getLong("t") > limit) kept.put(it) }
        return kept
    }

    private fun norm(s: String) = s.lowercase(Locale("tr")).filter { it.isLetterOrDigit() }

    private fun suggest(fromPhoto: Boolean) {
        if (busy) return
        if (key.isBlank()) return tell("Önce API anahtarını gir.")
        if (!fromPhoto && products.isEmpty()) return tell("Önce dolabı taramalısın.")
        busy = true
        tell(if (fromPhoto) "Dolabını inceliyorum." else "Yeni bir tarif arıyorum.")
        lifecycleScope.launch {
            try {
                val image = if (fromPhoto) withContext(Dispatchers.IO) { encode() } else null
                val past = history()
                val used = (0 until past.length()).map { past.getJSONObject(it).getString("n") }.toMutableList()
                var done = false
                for (attempt in 1..3) {
                    val j = withContext(Dispatchers.IO) { ask(image, used) }
                    val found = j.getString("urunler")
                    val name = j.getString("ad")
                    if (found.isBlank()) { tell("Fotoğrafta yiyecek göremedim. Tekrar çek."); done = true; break }
                    if (used.any { norm(it) == norm(name) }) continue
                    products = found
                    recipe = "$name\n\n${j.getString("tarif")}"
                    past.put(JSONObject().put("n", name).put("t", System.currentTimeMillis()))
                    prefs.edit().putString("history", past.toString()).apply()
                    status = "Tarifin hazır: $name"
                    say("$status. Dinlemek için oku de.")
                    done = true
                    break
                }
                if (!done) tell("Yeni bir tarif bulamadım. Dolabı farklı malzemelerle tekrar tara.")
            } catch (e: Exception) {
                tell("Bir sorun oldu. İnterneti ve anahtarı kontrol et.")
                status += " (${e.message})"
            } finally { busy = false }
        }
    }

    private fun encode(): String {
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(photo)) { d, info, _ ->
            val s = maxOf(1f, maxOf(info.size.width, info.size.height) / 1568f)
            d.setTargetSize((info.size.width / s).toInt(), (info.size.height / s).toInt())
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun ask(image: String?, used: List<String>): JSONObject {
        val source = if (image != null) "Fotoğraftaki yiyecekleri tanı." else "Dolaptaki ürünler: $products."
        val prompt = """$source Bu ürünlerle (tuz, yağ, baharat serbest) protein, sebze ve karbonhidrat dengesi gözeten tek bir Türkçe tarif ver.
Şu yemekleri, farklı adla bile olsa, verme: ${used.joinToString()}.
Yalnızca JSON döndür: {"urunler":"virgülle ayrılmış liste","ad":"yemek adı","tarif":"süre, porsiyon, malzemeler, numaralı adımlar, yaklaşık kalori ve besin dengesi; düz metin"}
Yiyecek yoksa urunler boş olsun."""
        val content = JSONArray()
        if (image != null) content.put(JSONObject().put("type", "image").put("source",
            JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", image)))
        content.put(JSONObject().put("type", "text").put("text", prompt))
        val body = JSONObject().put("model", "claude-sonnet-5-6").put("max_tokens", 4000)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 90000; c.doOutput = true
        c.setRequestProperty("content-type", "application/json")
        c.setRequestProperty("x-api-key", key)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        if (c.responseCode != 200) error("Sunucu hatası ${c.responseCode}")
        val blocks = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("content")
        val text = (0 until blocks.length()).joinToString("") { blocks.getJSONObject(it).optString("text") }
        return JSONObject(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1))
    }
}
