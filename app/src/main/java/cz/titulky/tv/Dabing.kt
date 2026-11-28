package cz.titulky.tv

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dabing prekladu: hlas sa prehráva v telefóne (slúchadlá / reproduktor).
 * Režimy: 0 = vypnuté, 1 = Gemini TTS (používa Gemini kľúč), 2 = ElevenLabs, 3 = hlas z telefónu (zadarmo).
 * Pri chybe online hlasu (limit, bez internetu) sa dá automaticky prepnúť na hlas z telefónu.
 * Hlas podľa postavy: každé meno dostane svoj stály hlas (uložený v telefóne).
 */
object Dabing {
    const val VYPNUTE = 0
    const val GEMINI = 1
    const val ELEVEN = 2
    const val TELEFON = 3
    const val HLAS_POSTAVA = 0
    const val HLAS_ZENA = 1
    const val HLAS_MUZ = 2
    const val VYCHODZI_TTS_MODEL = "gemini-3.8-flash-lite-tts"
    private const val ELEVEN_MODEL = "eleven_flash_v2_5"

    private var prefs: SharedPreferences? = null
    private var appCtx: Context? = null
    private var dir: File? = null
    @Volatile private var onlinePauzaDo = 0L
    private var tts: TextToSpeech? = null
    private val vlakno = Executors.newSingleThreadExecutor()
    private val fronta = AtomicInteger(0)
    @Volatile private var poslednyText = ""
    @Volatile private var poslednyCas = 0L
    @Volatile private var generacia = 0
    @Volatile private var zastav: (() -> Unit)? = null
    @Volatile var poslednaChyba = ""
        private set

    private val MENO = Regex("^([A-Z][A-Za-z0-9 .'-]{1,24}):\\s*(.+)$")
    private val ZENY = setOf("lucia", "maya", "mia", "nadia", "vivian")
    private val MUZI = setOf("jason", "leo", "jay", "tomas", "boobie", "dre'quan", "cal", "raul", "brian")
    private val GEMINI_ZENY = listOf("Kore", "Leda", "Aoede", "Zephyr", "Callirrhoe")
    private val GEMINI_MUZI = listOf("Charon", "Puck", "Orus", "Fenrir", "Enceladus")

    @Synchronized
    fun init(c: Context) {
        if (prefs != null) return
        val app = c.applicationContext
        appCtx = app
        prefs = app.getSharedPreferences("dabing", Context.MODE_PRIVATE)
        dir = app.cacheDir
        Spotreba.init(app)
        hlasyDir = File(app.filesDir, "hlasy").apply { mkdirs() }
    }

    var rezim: Int
        get() = prefs?.getInt("rezim", VYPNUTE) ?: VYPNUTE
        set(v) { prefs?.edit()?.putInt("rezim", v)?.apply() }

    /** Podľa postavy / vždy ženský / vždy mužský hlas. */
    var hlasVolba: Int
        get() = prefs?.getInt("hlasVolba", HLAS_POSTAVA) ?: HLAS_POSTAVA
        set(v) { prefs?.edit()?.putInt("hlasVolba", v)?.apply() }

    /** Hlasitosť dabingu 0–100 %. */
    var hlasitost: Int
        get() = (prefs?.getInt("hlasitost", 100) ?: 100).coerceIn(0, 100)
        set(v) { prefs?.edit()?.putInt("hlasitost", v.coerceIn(0, 100))?.apply() }

    /** Nový riadok preruší hlas predchádzajúceho. */
    var prerusit: Boolean
        get() = prefs?.getBoolean("prerusit", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("prerusit", v)?.apply() }

    /** Keď online hlas zlyhá (limit 429, bez internetu), hrať hlas z telefónu namiesto ticha. */
    var zalohaTelefon: Boolean
        get() = prefs?.getBoolean("zalohaTelefon", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("zalohaTelefon", v)?.apply() }

    var ttsModel: String
        get() = (prefs?.getString("ttsModel", null) ?: VYCHODZI_TTS_MODEL).ifBlank { VYCHODZI_TTS_MODEL }
        set(v) { prefs?.edit()?.putString("ttsModel", v.trim())?.apply() }

    var elevenKlic: String
        get() = Sifra.desifruj(prefs?.getString("elevenKlic", "") ?: "")
        set(v) { prefs?.edit()?.putString("elevenKlic", Sifra.zasifruj(v.trim()))?.apply() }

    private var hlasyDir: File? = null

    /** Ručné priradenie hlasov: riadky "Postava=Hlas" (napr. Jason=Charon alebo ElevenLabs ID). */
    var rucneHlasy: String
        get() = prefs?.getString("rucneHlasy", "") ?: ""
        set(v) { prefs?.edit()?.putString("rucneHlasy", v)?.apply() }

    private fun rucnyHlas(meno: String?): String? {
        if (meno == null) return null
        for (r in rucneHlasy.lines()) {
            val i = r.indexOf('=')
            if (i > 0 && r.substring(0, i).trim().equals(meno, true)) return r.substring(i + 1).trim().ifEmpty { null }
        }
        return null
    }

    fun velkostHlasov(): Long = hlasyDir?.listFiles()?.sumOf { it.length() } ?: 0L

    fun vymazHlasy() { hlasyDir?.listFiles()?.forEach { it.delete() } }

    /** Zvuk z disku (alebo nový z internetu a uloží sa). Rovnaká veta + hlas sa už nikdy neplatí znova. */
    private fun zCache(typ: String, hlas: String, text: String, vyrob: () -> ByteArray): ByteArray {
        val f = hlasyDir?.let { File(it, typ + "_" + (hlas + "|" + text).hashCode().toUInt().toString(16) + "_" + text.length) }
        if (f != null && f.exists()) {
            val b = runCatching { f.readBytes() }.getOrNull()
            if (b != null && b.isNotEmpty()) { Spotreba.pridaj("hlasCache"); return b }
        }
        val b = vyrob()
        if (f != null && b.isNotEmpty()) runCatching { f.writeBytes(b) }
        return b
    }

    var elevenHlasZena: String
        get() = prefs?.getString("elevenZena", "") ?: ""
        set(v) { prefs?.edit()?.putString("elevenZena", v.trim())?.apply() }

    var elevenHlasMuz: String
        get() = prefs?.getString("elevenMuz", "") ?: ""
        set(v) { prefs?.edit()?.putString("elevenMuz", v.trim())?.apply() }

    /** Zabudne priradené hlasy postáv (po zmene hry). */
    fun zabudniHlasy() {
        val p = prefs ?: return
        val e = p.edit()
        for (k in p.all.keys) if (k.startsWith("hlas_") || k.startsWith("cnt_")) e.remove(k)
        e.apply()
    }

    /** Rýchle zapnutie/vypnutie. Pri zapnutí sa vráti posledný zvolený hlas. */
    fun prepni() {
        val p = prefs ?: return
        if (rezim != VYPNUTE) {
            p.edit().putInt("posledny", rezim).apply()
            rezim = VYPNUTE
            generacia++
            zastav?.invoke()
        } else {
            val posledny = p.getInt("posledny", GEMINI)
            rezim = if (posledny == VYPNUTE) GEMINI else posledny
        }
    }

    /** Zavolá sa s hotovým prekladom (riadky "MENO: veta"). */
    fun povedz(preklad: String) {
        if (prefs == null || rezim == VYPNUTE) return
        val ted = System.currentTimeMillis()
        if (preklad == poslednyText && ted - poslednyCas < 6000) return
        poslednyText = preklad
        poslednyCas = ted
        if (prerusit) { generacia++; zastav?.invoke() }
        val gen = generacia
        for (riadok in preklad.split("\n")) {
            val t = riadok.trim()
            if (t.isEmpty()) continue
            val m = MENO.find(t)
            val meno = m?.groupValues?.get(1)
            val veta = (m?.groupValues?.get(2) ?: t).trim()
            if (veta.length < 2) continue
            if (fronta.get() >= 3) continue // dabing by inak zaostával za hrou
            fronta.incrementAndGet()
            vlakno.execute {
                try {
                    if (!(prerusit && gen != generacia)) prehraj(veta, meno, gen)
                    poslednaChyba = ""
                } catch (e: Exception) {
                    poslednaChyba = e.message ?: e.javaClass.simpleName
                } finally {
                    fronta.decrementAndGet()
                }
            }
        }
    }

    /** Test z nastavení – vyhodí výnimku s popisom chyby. */
    fun test() { generacia++; prehraj("Ahoj, toto je skúška dabingu.", null, generacia, true) }

    private fun jeZena(meno: String): Boolean {
        val m = meno.lowercase()
        return when {
            m in ZENY -> true
            m in MUZI -> false
            else -> m.endsWith("a")
        }
    }

    /** Stály hlas postavy: prvé meno dostane prvý hlas, ďalšie ďalšie (uloží sa). */
    private fun indexHlasu(meno: String, zena: Boolean, pocet: Int): Int {
        val p = prefs ?: return 0
        val kluc = "hlas_" + (if (zena) "z_" else "m_") + meno.lowercase()
        if (p.contains(kluc)) return p.getInt(kluc, 0) % pocet
        val cnt = "cnt_" + (if (zena) "z" else "m")
        val dalsi = p.getInt(cnt, 0)
        p.edit().putInt(kluc, dalsi).putInt(cnt, dalsi + 1).apply()
        return dalsi % pocet
    }

    private fun prehraj(text: String, meno: String?, gen: Int, bezZalohy: Boolean = false) {
        val zena = when (hlasVolba) {
            HLAS_ZENA -> true
            HLAS_MUZ -> false
            else -> if (meno == null) false else jeZena(meno)
        }
        if (rezim == TELEFON) { prehrajTelefon(text, meno, zena, gen); return }
        val zaloha = zalohaTelefon && !bezZalohy
        // online hlas nedávno zlyhal → rovno hlas z telefónu, nech sa nečaká na každú chybu
        if (zaloha && System.currentTimeMillis() < onlinePauzaDo) { prehrajTelefon(text, meno, zena, gen); return }
        try {
            prehrajOnline(text, meno, zena, gen)
        } catch (e: Exception) {
            if (!zaloha) throw e
            val m = e.message ?: e.javaClass.simpleName
            poslednaChyba = "Online hlas nejde, hrá hlas z telefónu ($m)"
            onlinePauzaDo = System.currentTimeMillis() +
                (if (m.contains("429") || m.contains("quota", true)) 60_000L else 15_000L)
            prehrajTelefon(text, meno, zena, gen)
        }
    }

    private fun prehrajOnline(text: String, meno: String?, zena: Boolean, gen: Int) {
        when (rezim) {
            GEMINI -> {
                val zoznam = if (zena) GEMINI_ZENY else GEMINI_MUZI
                // rozprávač (riadky bez mena) a pevná voľba = prvý hlas; postavy dostávajú ďalšie
                val idx = if (meno == null || hlasVolba != HLAS_POSTAVA) 0 else indexHlasu(meno, zena, zoznam.size)
                val hlasG = rucnyHlas(meno) ?: zoznam[idx]
                prehrajPcm(zCache("g", hlasG, text) { geminiTts(text, hlasG) }, gen)
            }
            ELEVEN -> {
                val hlas = rucnyHlas(meno) ?: if (zena) elevenHlasZena else elevenHlasMuz
                if (hlas.isBlank()) throw IllegalStateException("Zadaj ID hlasu pre ElevenLabs")
                prehrajMp3(zCache("e", hlas, text) { elevenTts(text, hlas) }, gen)
            }
        }
    }

    /** Hlas zabudovaný v telefóne (Google / Samsung): zadarmo, bez internetu, bez limitov. */
    @Synchronized
    private fun ttsDaj(): TextToSpeech {
        tts?.let { return it }
        val app = appCtx ?: throw IllegalStateException("Dabing nie je pripravený")
        val latch = CountDownLatch(1)
        val stav = AtomicInteger(TextToSpeech.ERROR)
        val t = TextToSpeech(app) { s -> stav.set(s); latch.countDown() }
        if (!latch.await(5, TimeUnit.SECONDS) || stav.get() != TextToSpeech.SUCCESS) {
            runCatching { t.shutdown() }
            throw IllegalStateException("Hlas z telefónu sa nepodarilo spustiť (Nastavenia → Všeobecné → Prevod textu na reč)")
        }
        t.setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        tts = t
        return t
    }

    private fun prehrajTelefon(text: String, meno: String?, zena: Boolean, gen: Int) {
        if (preruseny(gen)) return
        val t = ttsDaj()
        val app = appCtx ?: return
        val jazyk = Nastaveni(app).jazykNeboCs
        val r = t.setLanguage(Locale.forLanguageTag(jazyk))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
            throw IllegalStateException("Telefón nemá hlas pre jazyk „$jazyk“ (Nastavenia → Všeobecné → Prevod textu na reč → stiahnuť jazyk)")
        // výška hlasu: žena vyššie, muž nižšie, každá postava trochu inak; ručne sa dá zadať číslo (napr. Jason=0.8)
        val zakladna = if (zena) 1.2f else 0.85f
        val pitch = rucnyHlas(meno)?.replace(',', '.')?.toFloatOrNull()
            ?: if (meno == null || hlasVolba != HLAS_POSTAVA) (if (meno == null) 1.0f else zakladna)
            else zakladna + (indexHlasu(meno, zena, 5) - 2) * 0.06f
        t.setPitch(pitch.coerceIn(0.5f, 2.0f))
        t.setSpeechRate(1.05f)
        val id = "dab" + System.nanoTime()
        val latch = CountDownLatch(1)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { latch.countDown() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { latch.countDown() }
        })
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, hlasitost / 100f) }
        zastav = { runCatching { t.stop() }; latch.countDown() }
        try {
            if (t.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) != TextToSpeech.SUCCESS)
                throw IllegalStateException("Hlas z telefónu nepustil text")
            Spotreba.pridaj("hlasTelefon")
            var cakam = 0
            while (!latch.await(100, TimeUnit.MILLISECONDS) && cakam < 300 && !preruseny(gen) && rezim != VYPNUTE) cakam++
        } finally {
            zastav = null
            if (preruseny(gen) || rezim == VYPNUTE) runCatching { t.stop() }
        }
    }

    private fun post(adresa: String, hlavicky: Map<String, String>, telo: String, cakanie: Int): ByteArray {
        val s = URL(adresa).openConnection() as HttpURLConnection
        try {
            s.connectTimeout = 5000
            s.readTimeout = cakanie
            s.requestMethod = "POST"
            s.doOutput = true
            s.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            for ((k, v) in hlavicky) s.setRequestProperty(k, v)
            s.outputStream.use { it.write(telo.toByteArray(Charsets.UTF_8)) }
            val kod = s.responseCode
            val prud = if (kod in 200..299) s.inputStream else s.errorStream
            val data = prud?.use { it.readBytes() } ?: ByteArray(0)
            if (kod !in 200..299) throw IllegalStateException("HTTP $kod: " + String(data, Charsets.UTF_8).take(200))
            return data
        } finally {
            s.disconnect()
        }
    }

    private fun geminiTts(text: String, hlas: String): ByteArray {
        val kluc = Gemini.klic
        if (kluc.isBlank()) throw IllegalStateException("Chýba Gemini API kľúč")
        val telo = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                    .put("prebuiltVoiceConfig", JSONObject().put("voiceName", hlas)))))
        Spotreba.pridaj("hlasGemini")
        val odpoved = post(
            "https://generativelanguage.googleapis.com/v1beta/models/$ttsModel:generateContent",
            mapOf("x-goog-api-key" to kluc), telo.toString(), 15000
        )
        val casti = JSONObject(String(odpoved, Charsets.UTF_8)).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        for (i in 0 until casti.length()) {
            val inline = casti.getJSONObject(i).optJSONObject("inlineData") ?: continue
            return Base64.decode(inline.getString("data"), Base64.DEFAULT)
        }
        throw IllegalStateException("Gemini nevrátil zvuk")
    }

    private fun elevenTts(text: String, hlas: String): ByteArray {
        if (elevenKlic.isBlank()) throw IllegalStateException("Chýba ElevenLabs API kľúč")
        Spotreba.pridaj("hlasEleven"); Spotreba.pridaj("znakyEleven", text.length)
        val telo = JSONObject().put("text", text).put("model_id", ELEVEN_MODEL)
        return post(
            "https://api.elevenlabs.io/v1/text-to-speech/$hlas?output_format=mp3_44100_128",
            mapOf("xi-api-key" to elevenKlic), telo.toString(), 15000
        )
    }

    private fun preruseny(gen: Int) = prerusit && gen != generacia

    /** Gemini TTS vracia surový zvuk PCM 16-bit, mono, 24 kHz. */
    private fun prehrajPcm(pcm: ByteArray, gen: Int) {
        if (pcm.isEmpty() || preruseny(gen)) return
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.setVolume(hlasitost / 100f)
            track.write(pcm, 0, pcm.size)
            zastav = { runCatching { track.stop() } }
            track.play()
            val koniec = System.currentTimeMillis() + pcm.size / 2 * 1000L / 24000 + 150
            while (System.currentTimeMillis() < koniec && !preruseny(gen) && rezim != VYPNUTE) Thread.sleep(40)
        } finally {
            zastav = null
            runCatching { track.stop() }
            track.release()
        }
    }

    private fun prehrajMp3(data: ByteArray, gen: Int) {
        val d = dir ?: return
        if (preruseny(gen)) return
        val f = File(d, "dabing.mp3")
        f.writeBytes(data)
        val latch = CountDownLatch(1)
        val mp = MediaPlayer()
        try {
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { latch.countDown() }
            mp.setOnErrorListener { _, _, _ -> latch.countDown(); true }
            mp.prepare()
            val v = hlasitost / 100f
            mp.setVolume(v, v)
            zastav = { latch.countDown() }
            mp.start()
            var cakam = 0
            while (!latch.await(100, TimeUnit.MILLISECONDS) && cakam < 300 && !preruseny(gen) && rezim != VYPNUTE) cakam++
        } finally {
            zastav = null
            runCatching { mp.stop() }
            runCatching { mp.release() }
        }
    }
}
