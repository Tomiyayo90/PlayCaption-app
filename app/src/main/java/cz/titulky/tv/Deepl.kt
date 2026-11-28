package cz.titulky.tv

import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * DeepL preklad (voliteľný). Bezplatný účet DeepL API Free: 500 000 znakov mesačne.
 * Kľúč sa ukladá šifrovane len v tomto telefóne, nikdy do kódu ani na GitHub.
 *
 * Výber prekladača (pre titulky aj preklad obrazovky):
 *  0 = Automaticky: Gemini, pri chybe/limite DeepL, potom bezplatné (Google, Microsoft, ML Kit)
 *  1 = Len Gemini (pri chybe bezplatné)
 *  2 = Len DeepL (pri chybe bezplatné)
 *  3 = Len bezplatné
 */
object Deepl {
    const val AUTO = 0
    const val LEN_GEMINI = 1
    const val LEN_DEEPL = 2
    const val BEZPLATNE = 3

    private var prefs: SharedPreferences? = null
    private val pamet = LruCache<String, String>(2000)
    @Volatile private var pauzaDo = 0L
    @Volatile var poslednaChyba = ""
        private set

    @Synchronized
    fun init(c: Context) {
        if (prefs != null) return
        prefs = c.applicationContext.getSharedPreferences("deepl", Context.MODE_PRIVATE)
        Spotreba.init(c.applicationContext)
    }

    var klic: String
        get() = Sifra.desifruj(prefs?.getString("klic", "") ?: "")
        set(v) { prefs?.edit()?.putString("klic", Sifra.zasifruj(v.trim()))?.apply() }

    var rezim: Int
        get() = (prefs?.getInt("rezim", AUTO) ?: AUTO).coerceIn(0, 3)
        set(v) { prefs?.edit()?.putInt("rezim", v.coerceIn(0, 3))?.apply() }

    fun pripravene(): Boolean = prefs != null && klic.isNotBlank()

    /** Má sa skúšať Gemini / DeepL podľa zvoleného režimu? */
    fun smieGemini(): Boolean = rezim == AUTO || rezim == LEN_GEMINI
    fun smieDeepl(): Boolean = rezim == AUTO || rezim == LEN_DEEPL

    private fun cielovy(jazyk: String): String = when (jazyk.lowercase()) {
        "pt" -> "PT-PT"
        "en" -> "EN-US"
        else -> jazyk.uppercase()
    }

    /** Jeden text; null = nepodarilo sa (vtedy sa ide na ďalší prekladač). */
    fun preloz(text: String, jazyk: String): String? {
        if (!pripravene()) return null
        val kl = jazyk + "|" + text
        pamet.get(kl)?.let { Spotreba.pridaj("pamet"); return it }
        if (System.currentTimeMillis() < pauzaDo) return null
        return try {
            val v = volaj(listOf(text), jazyk).firstOrNull()?.takeIf { it.isNotBlank() }
            if (v != null) pamet.put(kl, v)
            poslednaChyba = ""
            v
        } catch (e: Exception) {
            nastavChybu(e); null
        }
    }

    /** Viac textov naraz (preklad obrazovky) – jedno volanie. Pri chybe vyhodí výnimku. */
    fun prelozViac(texty: List<String>, jazyk: String): List<String> {
        if (!pripravene()) throw IllegalStateException("DeepL nie je pripravený")
        if (System.currentTimeMillis() < pauzaDo) throw IllegalStateException("DeepL má pauzu: $poslednaChyba")
        val vysl = arrayOfNulls<String>(texty.size)
        val chyba = ArrayList<Int>()
        for (i in texty.indices) {
            val z = pamet.get(jazyk + "|" + texty[i])
            if (z != null) vysl[i] = z else chyba.add(i)
        }
        if (chyba.isNotEmpty()) {
            try {
                val novy = volaj(chyba.map { texty[it] }, jazyk)
                for ((n, i) in chyba.withIndex()) {
                    val p = novy.getOrNull(n)?.trim() ?: ""
                    vysl[i] = p
                    if (p.isNotEmpty()) pamet.put(jazyk + "|" + texty[i], p)
                }
                poslednaChyba = ""
            } catch (e: Exception) { nastavChybu(e); throw e }
        }
        return vysl.mapIndexed { i, v -> v ?: texty[i] }
    }

    /** Na test v nastaveniach – vyhodí výnimku s popisom chyby. */
    fun test(jazyk: String): String = volaj(listOf("Hey, you got the keys? We gotta bounce."), jazyk).first()

    private fun nastavChybu(e: Exception) {
        val m = e.message ?: e.javaClass.simpleName
        poslednaChyba = m
        // 456 = vyčerpaný mesačný limit znakov, 429 = príliš veľa požiadaviek
        pauzaDo = System.currentTimeMillis() + when {
            m.startsWith("HTTP 456") -> 10 * 60_000L
            m.startsWith("HTTP 429") -> 60_000L
            m.startsWith("HTTP 403") -> 5 * 60_000L
            else -> 20_000L
        }
    }

    private fun volaj(texty: List<String>, jazyk: String): List<String> {
        val k = klic
        // bezplatné kľúče končia ":fx" a idú na iný server
        val adresa = (if (k.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com") + "/v2/translate"
        val telo = JSONObject()
            .put("text", JSONArray(texty))
            .put("source_lang", "EN")
            .put("target_lang", cielovy(jazyk))
        val s = URL(adresa).openConnection() as HttpURLConnection
        try {
            s.connectTimeout = 3000
            s.readTimeout = 7000
            s.requestMethod = "POST"
            s.doOutput = true
            s.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            s.setRequestProperty("Authorization", "DeepL-Auth-Key $k")
            s.outputStream.use { it.write(telo.toString().toByteArray(Charsets.UTF_8)) }
            val kod = s.responseCode
            val prud = if (kod in 200..299) s.inputStream else s.errorStream
            val data = prud?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
            if (kod !in 200..299) throw IllegalStateException("HTTP $kod: " + data.take(160))
            val pole = JSONObject(data).getJSONArray("translations")
            Spotreba.pridaj("deepl", texty.size)
            Spotreba.pridaj("znakyDeepl", texty.sumOf { it.length })
            return (0 until pole.length()).map { pole.getJSONObject(it).optString("text").trim() }
        } finally {
            s.disconnect()
        }
    }
}
