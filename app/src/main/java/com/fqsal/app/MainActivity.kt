@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.fqsal.app

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.*
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import kotlin.math.*

// 1) Get a free client id at https://devportal.jamendo.com and paste it here.
const val CLIENT_ID = "PASTE_YOUR_JAMENDO_CLIENT_ID"

// ---------- Parameters (same as the photo) ----------
data class Pm(val k: String, val name: String, val unit: String, val lo: Float, val hi: Float, val log: Boolean = false)

val PMS = listOf(
    Pm("tv", "Treble Volume", "dB", -12f, 12f), Pm("tf", "Treble Frequency", "Hz", 4000f, 16000f, true),
    Pm("bv", "Bass Volume", "dB", -12f, 12f), Pm("bf", "Bass Frequency", "Hz", 20f, 250f, true),
    Pm("nf", "Normal Frequency", "Hz", 500f, 2000f, true), Pm("nv", "Normal Volume", "dB", -12f, 12f),
    Pm("mv", "Master Volume", "%", 0f, 100f)
)
val D0 = mapOf("tv" to 0f, "tf" to 8000f, "bv" to 0f, "bf" to 60f, "nf" to 1000f, "nv" to 0f, "mv" to 70f)
val PRESETS: Map<String, Map<String, Float>> = mapOf(
    "Flat" to mapOf(),
    "Headphones" to mapOf("bv" to 3f, "bf" to 80f, "tv" to 1.5f),
    "Speaker" to mapOf("bv" to 4f, "bf" to 100f, "tv" to 2f, "tf" to 10000f, "nv" to 1f),
    "Sony HT-IV300" to mapOf("bv" to 5f, "bf" to 70f, "tv" to 2.5f, "nv" to 2f, "nf" to 1500f, "mv" to 75f),
    "Car" to mapOf("bv" to 4f, "bf" to 90f, "tv" to 3f, "tf" to 10000f, "nv" to -1f, "nf" to 800f)
)

fun Pm.toT(v: Float) = if (log) ln(v / lo) / ln(hi / lo) else (v - lo) / (hi - lo)
fun Pm.toV(t: Float): Float {
    val v = if (log) lo * (hi / lo).pow(t) else lo + (hi - lo) * t
    return when (unit) {
        "dB" -> (v * 2).roundToInt() / 2f
        "%" -> v.roundToInt().toFloat()
        else -> { val s = if (v >= 2000) 100 else if (v >= 200) 10 else 1; (v / s).roundToInt() * s.toFloat() }
    }
}
fun Pm.fmt(v: Float): String = when (unit) {
    "dB" -> if (v == 0f) "0 dB" else "%+.1f dB".format(v)
    "%" -> "${v.roundToInt()}%"
    else -> if (v >= 1000) "%.1f kHz".format(v / 1000) else "${v.roundToInt()} Hz"
}

// ---------- Real DSP: low shelf (bass) + peaking (normal) + high shelf (treble) ----------
class EqProcessor : BaseAudioProcessor() {
    private class Bq { var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0 }
    private val f = Array(3) { Bq() }
    private var z = DoubleArray(0)
    private var pre = 1.0
    @Volatile private var dirty = true
    @Volatile private var par = DoubleArray(6)

    fun set(bf: Float, bv: Float, tf: Float, tv: Float, nf: Float, nv: Float) {
        par = doubleArrayOf(bf.toDouble(), bv.toDouble(), tf.toDouble(), tv.toDouble(), nf.toDouble(), nv.toDouble()); dirty = true
    }

    private fun coef(b: Bq, type: Int, fq: Double, g: Double, sr: Double) {
        val a = 10.0.pow(g / 40); val w = 2 * PI * min(fq, sr * 0.45) / sr
        val c = cos(w); val s = sin(w); val al = s / (2 * 0.7071); val sq = 2 * sqrt(a) * al
        val b0: Double; val b1: Double; val b2: Double; val a0: Double; val a1: Double; val a2: Double
        when (type) {
            0 -> { b0 = a * ((a + 1) - (a - 1) * c + sq); b1 = 2 * a * ((a - 1) - (a + 1) * c); b2 = a * ((a + 1) - (a - 1) * c - sq)
                a0 = (a + 1) + (a - 1) * c + sq; a1 = -2 * ((a - 1) + (a + 1) * c); a2 = (a + 1) + (a - 1) * c - sq }
            1 -> { b0 = a * ((a + 1) + (a - 1) * c + sq); b1 = -2 * a * ((a - 1) + (a + 1) * c); b2 = a * ((a + 1) + (a - 1) * c - sq)
                a0 = (a + 1) - (a - 1) * c + sq; a1 = 2 * ((a - 1) - (a + 1) * c); a2 = (a + 1) - (a - 1) * c - sq }
            else -> { b0 = 1 + s / 2 * a; b1 = -2 * c; b2 = 1 - s / 2 * a; a0 = 1 + s / 2 / a; a1 = -2 * c; a2 = 1 - s / 2 / a }
        }
        b.b0 = b0 / a0; b.b1 = b1 / a0; b.b2 = b2 / a0; b.a1 = a1 / a0; b.a2 = a2 / a0
    }

    private fun update() {
        val sr = inputAudioFormat.sampleRate.toDouble(); if (sr <= 0) return
        val p = par
        coef(f[0], 0, p[0], p[1], sr); coef(f[1], 2, p[4], p[5], sr); coef(f[2], 1, p[2], p[3], sr)
        pre = 10.0.pow(-max(0.0, max(p[1], max(p[3], p[5]))) / 20) // headroom so boosts never clip
        dirty = false
    }

    private fun run(c: Int, x0: Double): Double {
        var x = x0 * pre
        for (i in 0..2) {
            val b = f[i]; val o = (c * 3 + i) * 2
            val y = b.b0 * x + z[o]; z[o] = b.b1 * x - b.a1 * y + z[o + 1]; z[o + 1] = b.b2 * x - b.a2 * y; x = y
        }
        return x
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT)
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun onFlush() { z = DoubleArray(inputAudioFormat.channelCount * 6); dirty = true }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining(); if (n == 0) return
        if (dirty) update()
        val out = replaceOutputBuffer(n); val ch = inputAudioFormat.channelCount
        val s16 = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
        var c = 0
        while (inputBuffer.hasRemaining()) {
            if (s16) out.putShort((run(c, inputBuffer.short / 32768.0) * 32768.0).roundToInt().coerceIn(-32768, 32767).toShort())
            else out.putFloat(run(c, inputBuffer.float.toDouble()).toFloat())
            c = (c + 1) % ch
        }
        out.flip()
    }
}

// ---------- Search (Jamendo, FLAC stream) ----------
data class Song(val title: String, val artist: String, val url: String)

suspend fun searchSongs(q: String): List<Song> = withContext(Dispatchers.IO) {
    val u = "https://api.jamendo.com/v3.0/tracks/?client_id=$CLIENT_ID&format=json&limit=25&audioformat=flac&search=" + URLEncoder.encode(q, "UTF-8")
    val a = JSONObject(URL(u).readText()).getJSONArray("results")
    (0 until a.length()).map { a.getJSONObject(it) }
        .map { Song(it.getString("name"), it.getString("artist_name"), it.optString("audio").ifBlank { it.optString("audiodownload") }) }
        .filter { it.url.isNotBlank() }
}

// ---------- Engine: player + EQ + device presets ----------
class Engine(val ctx: Context) {
    val eq = EqProcessor()
    val player: ExoPlayer = ExoPlayer.Builder(ctx, object : DefaultRenderersFactory(ctx) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context).setEnableFloatOutput(true)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf<AudioProcessor>(eq)).build()
    }).build().also {
        it.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
    }
    private val sp = ctx.getSharedPreferences("eq", 0)
    val v = mutableStateMapOf<String, Float>()
    val n = mutableStateMapOf<String, Float>()
    var preset by mutableStateOf("Flat")
    var device by mutableStateOf("Phone speaker")
    var results by mutableStateOf(listOf<Song>())
    var status by mutableStateOf("Search any song or artist")
    var tv = false

    init {
        PMS.forEach { n[it.k] = sp.getFloat("n.${it.k}", D0[it.k]!!) }
        auto()
        ctx.getSystemService(AudioManager::class.java).registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { auto() }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { auto() }
        }, null)
    }

    fun load(name: String) {
        preset = name
        PMS.forEach { v[it.k] = sp.getFloat("$name.${it.k}", PRESETS[name]!![it.k] ?: D0[it.k]!!) }
        push()
    }
    fun set(k: String, x: Float) { v[k] = x; sp.edit().putFloat("$preset.$k", x).apply(); push() }
    fun setNormal(k: String) { n[k] = v[k]!!; sp.edit().putFloat("n.$k", v[k]!!).apply() }
    private fun push() {
        eq.set(v["bf"]!!, v["bv"]!!, v["tf"]!!, v["tv"]!!, v["nf"]!!, v["nv"]!!)
        player.volume = v["mv"]!! / 100f
    }

    // Detects the connected output (Bluetooth / wired / HDMI) and picks its preset automatically.
    fun auto() {
        val outs = ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val wired = outs.firstOrNull { it.type in listOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET) }
        val hdmi = outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_HDMI || it.type == AudioDeviceInfo.TYPE_HDMI_ARC }
        val name = (bt?.productName ?: wired?.productName ?: hdmi?.productName ?: "Phone speaker").toString()
        device = name
        val l = name.lowercase()
        load(when {
            "ht-iv300" in l -> "Sony HT-IV300"
            bt != null && listOf("speaker", "boom", "jbl", "soundbar", "ht-", "srs").any { it in l } -> "Speaker"
            bt != null || wired != null -> "Headphones"
            else -> "Speaker"
        })
    }

    suspend fun find(q: String) {
        status = "Searching…"
        try {
            results = searchSongs(q)
            status = if (results.isEmpty()) "No FLAC results (check CLIENT_ID)" else "${results.size} results • FLAC"
        } catch (e: Exception) { status = "Search failed: ${e.message}" }
    }
    fun play(i: Int) {
        player.setMediaItems(results.map {
            MediaItem.Builder().setUri(it.url).setMediaMetadata(MediaMetadata.Builder().setTitle(it.title).setArtist(it.artist).build()).build()
        }, i, 0)
        player.prepare(); player.play()
    }
}

// ---------- UI ----------
val Cy = Color(0xFF4DE1E8); val Pu = Color(0xFFA56CFF); val Mut = Color(0xFFA9B0C4)

@Composable fun Glass(content: @Composable ColumnScope.() -> Unit) {
    val s = RoundedCornerShape(22.dp)
    Column(Modifier.fillMaxWidth().clip(s).background(Color.White.copy(.08f)).border(1.dp, Color.White.copy(.16f), s).padding(16.dp), content = content)
}

fun mmss(ms: Long) = "${ms / 60000}:${"%02d".format(ms / 1000 % 60)}"

@Composable fun PlayerCard(e: Engine) {
    val p = e.player
    var pos by remember { mutableLongStateOf(0L) }; var dur by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }; var md by remember { mutableStateOf(MediaMetadata.EMPTY) }
    var fm by remember { mutableStateOf<Format?>(null) }
    var sh by remember { mutableStateOf(false) }; var rp by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { while (true) { pos = p.currentPosition; dur = max(0L, p.duration); playing = p.isPlaying; md = p.mediaMetadata; fm = p.audioFormat; delay(400) } }
    Glass {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(84.dp).clip(RoundedCornerShape(14.dp)).background(Brush.linearGradient(listOf(Cy, Pu))), contentAlignment = Alignment.Center) { Text("♫", fontSize = 36.sp, color = Color(0xFF0A0F22)) }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(md.title?.toString() ?: "Search a song to start", fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                Text(md.artist?.toString() ?: "—", color = Mut)
                Text(fm?.let { "${it.sampleMimeType?.substringAfter('/')?.uppercase()} • ${it.sampleRate / 1000.0} kHz • ${it.channelCount}ch" } ?: "", color = Cy, fontSize = 12.sp)
            }
        }
        Slider(value = if (dur > 0) pos.toFloat() / dur else 0f, onValueChange = { if (dur > 0) p.seekTo((it * dur).toLong()) },
            colors = SliderDefaults.colors(thumbColor = Color(0xFF7A7CFF), activeTrackColor = Cy, inactiveTrackColor = Color.White.copy(.18f)))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(mmss(pos), color = Mut, fontSize = 12.sp); Text(mmss(dur), color = Mut, fontSize = 12.sp) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton({ sh = !sh; p.shuffleModeEnabled = sh }) { Text("Shuffle", color = if (sh) Cy else Mut) }
            TextButton({ p.seekToPreviousMediaItem() }) { Text("|◀", fontSize = 22.sp) }
            TextButton({ if (p.isPlaying) p.pause() else p.play() }) { Text(if (playing) "❚❚" else "▶", fontSize = 26.sp) }
            TextButton({ p.seekToNextMediaItem() }) { Text("▶|", fontSize = 22.sp) }
            TextButton({ rp = !rp; p.repeatMode = if (rp) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF }) { Text("Repeat", color = if (rp) Cy else Mut) }
        }
    }
}

@Composable fun SearchCard(e: Engine) {
    var q by remember { mutableStateOf("") }
    val sc = rememberCoroutineScope()
    fun go() { if (q.isNotBlank()) sc.launch { e.find(q.trim()) } }
    Glass {
        Text("SEARCH", fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(q, { q = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Song or artist") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { go() }))
            Spacer(Modifier.width(8.dp)); Button({ go() }) { Text("Search") }
        }
        Text(e.status, color = Mut, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        e.results.forEachIndexed { i, s ->
            Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp)).background(Color.White.copy(.06f)).clickable { e.play(i) }.padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(s.title, Modifier.weight(1f), maxLines = 1); Text(s.artist, color = Mut, fontSize = 12.sp, maxLines = 1)
            }
        }
    }
}

@Composable fun ParamRow(e: Engine, p: Pm) {
    val v = e.v[p.k] ?: return; val nrm = e.n[p.k]!!
    Text("${p.name}: ${p.fmt(v)} (Range: ${p.fmt(p.lo)} to ${p.fmt(p.hi)}) • Normal Level: ${p.fmt(nrm)}", color = Mut, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(p.name.uppercase(), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        Row { TextButton({ e.set(p.k, nrm) }) { Text("Normal", fontSize = 11.sp) }; TextButton({ e.setNormal(p.k) }) { Text("Set Normal", fontSize = 11.sp) } }
    }
    if (e.tv) {
        // TV: focus the bar with the remote, then LEFT = decrease, RIGHT = increase
        var focused by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(17.dp))
            .background(if (focused) Cy.copy(.22f) else Color.White.copy(.08f))
            .border(2.dp, if (focused) Cy else Color.White.copy(.2f), RoundedCornerShape(17.dp))
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (ev.key) {
                    Key.DirectionLeft -> { e.set(p.k, p.toV((p.toT(v) - 0.02f).coerceIn(0f, 1f))); true }
                    Key.DirectionRight -> { e.set(p.k, p.toV((p.toT(v) + 0.02f).coerceIn(0f, 1f))); true }
                    else -> false
                }
            }
            .padding(horizontal = 12.dp, vertical = 12.dp)) {
            LinearProgressIndicator(progress = { p.toT(v).coerceIn(0f, 1f) }, Modifier.fillMaxSize(),
                color = Cy, trackColor = Color.White.copy(.15f))
        }
        Text(if (focused) "◀ ${p.fmt(v)} ▶" else p.fmt(v), fontSize = 16.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 4.dp))
    } else Slider(value = p.toT(v).coerceIn(0f, 1f), onValueChange = { e.set(p.k, p.toV(it)) },
        colors = SliderDefaults.colors(thumbColor = Color(0xFF7A7CFF), activeTrackColor = Cy, inactiveTrackColor = Color.White.copy(.18f)))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(p.fmt(p.lo), color = Mut, fontSize = 12.sp); Text(p.fmt(v), fontSize = 12.sp, fontWeight = FontWeight.Bold); Text(p.fmt(p.hi), color = Mut, fontSize = 12.sp)
    }
}

@Composable fun Left(e: Engine) {
    Text("Sonix: Lossless FLAC Player", fontSize = 22.sp, fontWeight = FontWeight.Bold)
    PlayerCard(e); SearchCard(e)
}

@Composable fun Right(e: Engine) {
    Text("AUDIOPHILE SOUND ENGINE", fontSize = 19.sp, fontWeight = FontWeight.Bold)
    Text("Output: ${e.device}", color = Mut, fontSize = 12.sp)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PRESETS.keys.forEach { name ->
            val sel = e.preset == name
            Text(name, Modifier.clip(RoundedCornerShape(20.dp)).background(if (sel) Cy else Color.White.copy(.1f)).clickable { e.load(name) }.padding(horizontal = 14.dp, vertical = 8.dp),
                color = if (sel) Color(0xFF07102A) else Color.White, fontSize = 13.sp)
        }
    }
    listOf("Treble" to listOf("tv", "tf"), "Bass" to listOf("bv", "bf"), "Frequency & Master" to listOf("nf", "nv", "mv")).forEach { (t, ks) ->
        Glass { Text(t.uppercase(), fontSize = 17.sp, fontWeight = FontWeight.Bold); ks.forEach { k -> ParamRow(e, PMS.first { it.k == k }) } }
    }
}

@Composable fun App(e: Engine) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(16.dp)) {
        if (maxWidth > 840.dp) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) { // TV / tablet
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) { Left(e) }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) { Right(e) }
        } else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) { Left(e); Right(e) }
    }
}


// ---------- Splash: logo, loading 0-100% in 5 s, then messages, then the app ----------
@Composable fun Splash(onDone: () -> Unit) {
    var progress by remember { mutableFloatStateOf(0f) }
    var msg by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val start = System.currentTimeMillis()
        while (progress < 1f) {
            progress = ((System.currentTimeMillis() - start) / 5000f).coerceAtMost(1f)
            delay(16)
        }
        msg = "Welcome to SONIX"; delay(1000)
        msg = "We Love All"; delay(2000)
        onDone()
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Image(painterResource(R.mipmap.ic_launcher), null, Modifier.size(160.dp).clip(RoundedCornerShape(32.dp)))
        Spacer(Modifier.height(28.dp))
        val m = msg
        if (m == null) {
            Text("Loading ${(progress * 100).toInt()}%", color = Mut, fontSize = 14.sp)
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(progress = { progress }, Modifier.width(240.dp).height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = Cy, trackColor = Color.White.copy(.18f))
        } else Text(m, fontSize = 24.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable fun Root(e: Engine) {
    var ready by remember { mutableStateOf(false) }
    if (ready) App(e) else Splash { ready = true }
}

class MainActivity : ComponentActivity() {
    private lateinit var engine: Engine
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = Engine(applicationContext)
        engine.tv = packageManager.hasSystemFeature("android.software.leanback")
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF0B1226), Color(0xFF1A1142)))).safeDrawingPadding()) {
                    CompositionLocalProvider(LocalContentColor provides Color.White) { Root(engine) }
                }
            }
        }
    }
    override fun onDestroy() { engine.player.release(); super.onDestroy() }
}
