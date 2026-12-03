package cz.titulky.tv

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Preklad celej obrazovky na požiadanie: vezme aktuálny snímok z PS5, pošle ho Gemini
 * (obrázok) a výsledok zobrazí ako titulok na TV. Pokrýva menu, ciele misií, nápovedy,
 * správy z telefónu v hre, GPS a text, ktorý bežné čítanie titulkov nezachytí.
 * Funguje len keď obraz ide cez pamäťovú cestu (v Zázname: „obraz: priamo do pamäte“).
 */
object PrekladObrazovky {
    @Volatile var caka = false
        private set
    private val ui = Handler(Looper.getMainLooper())
    private var app: Context? = null

    private var prefs: android.content.SharedPreferences? = null

    /** Automatický preklad: text na obrazovke sa číta v telefóne a preklad sa ukáže v okne vedľa. */
    var automat: Boolean
        get() = prefs?.getBoolean("automat", false) ?: false
        set(v) {
            prefs?.edit()?.putBoolean("automat", v)?.apply()
            if (!v) { cakajuci = null; zobrazeno = false; prazdnych = 0 }
        }

    /** Rýchly preklad obrazovky: ak je zadaný kľúč DeepL, skúsi sa najprv (je rýchlejší než Gemini). */
    var rychly: Boolean
        get() = prefs?.getBoolean("rychly", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("rychly", v)?.apply() }

    fun init(c: Context) {
        app = c.applicationContext
        Deepl.init(c)
        Kniznica.init(c)
        PpOcrVolba.obnov(c)
        if (prefs == null) prefs = c.applicationContext.getSharedPreferences("preklad_obrazovky", Context.MODE_PRIVATE)
    }

    // ---- ladenie ----
    private const val INTERVAL_MS = 350L    // ako často sa číta obraz (OCR v telefóne je zadarmo)
    private const val MIN_PISMEN = 20       // koľko písmen musí byť na obrazovke, aby to bolo menu/správa
    private const val MAX_ZA_MINUTU = 20    // poistka proti zbytočným volaniam prekladača
    private const val TRVANIE_TV_MS = 5000L // preklad na TV sám zmizne za 5 s, ak ho neobnovíme (nezostane visieť)
    private const val OBNOVA_MS = 2000L     // ako často sa nezmenený preklad obnovuje na TV
    private const val SIRKA_OKNA = 0.20f    // šírka okna s prekladom (podiel šírky obrazu)
    private const val PISMO_PX = 20f        // približná veľkosť písma v okne (obraz 1920 × 1080)

    @Volatile private var posl = 0L
    @Volatile private var zobrazeno = false
    @Volatile private var zobrazeneSlova: Set<String> = emptySet()
    @Volatile private var cakajuci: Set<String>? = null
    @Volatile private var prazdnych = 0
    @Volatile private var poslanoKedy = 0L
    @Volatile private var posledneBloky: List<Propojeni.Vysilac.Blok> = emptyList()
    private val zaneprazdneny = java.util.concurrent.atomic.AtomicBoolean(false)
    private val casy = java.util.ArrayDeque<Long>()
    private val rozpoznavac by lazy {
        com.google.mlkit.vision.text.TextRecognition.getClient(
            com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private fun toast(t: String) { app?.let { ui.post { Toast.makeText(it, t, Toast.LENGTH_LONG).show() } } }

    fun spusti(c: Context) {
        init(c)
        Gemini.init(c)
        Deepl.init(c)
        if (!Gemini.pripravene() && !Deepl.pripravene()) { toast("Najprv zadaj Gemini alebo DeepL API kľúč v nastaveniach."); return }
        caka = true
        toast("Prekladám obrazovku…")
        ui.postDelayed({
            if (caka) {
                caka = false
                toast("Nepodarilo sa získať snímku obrazu. Tento režim potrebuje, aby obraz išiel priamo do pamäte (pozri Záznam).")
            }
        }, 5000)
    }

    /** Volá sa z vlákna obrazu pri každom snímku (jednorazový preklad aj automatický). */
    fun priSnimku(c: Context, f: org.webrtc.VideoFrame, jazyk: String, zaloha: Zaloha, zobraz: (String) -> Unit) {
        if (prefs == null) init(c)
        if (caka) { snimek(f, jazyk, zaloha, zobraz); return }
        if (automat) runCatching { automaticky(f, jazyk, zaloha) }
    }

    /** Záložný prekladač: (text, hotovo, chyba). */
    fun interface Zaloha { fun preloz(text: String, hotovo: (String) -> Unit, chyba: (String) -> Unit) }

    private fun zalohou(texty: List<String>, zaloha: Zaloha): List<String> {
        val vysl = arrayOfNulls<String>(texty.size)
        val zamok = java.util.concurrent.CountDownLatch(texty.size)
        for ((i, t) in texty.withIndex()) {
            zaloha.preloz(t, { vysl[i] = it; zamok.countDown() }, { zamok.countDown() })
        }
        zamok.await(10, java.util.concurrent.TimeUnit.SECONDS)
        return vysl.map { it ?: "" }
    }

    /**
     * Preklad viacerých textov podľa výberu v nastaveniach: Gemini → (pri chybe/limite) DeepL →
     * bezplatné prekladače (Google, Microsoft, ML Kit v telefóne).
     */
    private fun prelozTexty(texty: List<String>, jazyk: String, zaloha: Zaloha): List<String> {
        // 0) offline balíček: čo je v ňom, neplatí sa; na prekladač idú len neznáme vety
        val vysl = arrayOfNulls<String>(texty.size)
        val chyba = ArrayList<Int>()
        for (i in texty.indices) {
            val h = Kniznica.najdi(texty[i])
            if (h != null) vysl[i] = h else chyba.add(i)
        }
        if (chyba.isEmpty()) return vysl.map { it ?: "" }
        Kniznica.aiPouzity(chyba.size)
        val nezname = chyba.map { texty[it] }
        val prelozene = prelozPrekladacom(nezname, jazyk, zaloha)
        for ((n, i) in chyba.withIndex()) vysl[i] = prelozene.getOrNull(n) ?: texty[i]
        return vysl.mapIndexed { i, v -> v ?: texty[i] }
    }

    private fun prelozPrekladacom(texty: List<String>, jazyk: String, zaloha: Zaloha): List<String> {
        // rýchly režim: DeepL najprv (odpoveď za zlomok sekundy), Gemini ako druhý
        val deeplPrvy = rychly && Deepl.smieDeepl() && Deepl.pripravene()
        if (deeplPrvy) {
            try { return Deepl.prelozViac(texty, jazyk) } catch (_: Exception) { }
        }
        if (Deepl.smieGemini() && Gemini.pripravene()) {
            try { return Gemini.prelozViac(texty, jazyk) } catch (_: Exception) { }
        }
        if (!deeplPrvy && Deepl.smieDeepl() && Deepl.pripravene()) {
            try { return Deepl.prelozViac(texty, jazyk) } catch (_: Exception) { }
        }
        return zalohou(texty, zaloha)
    }

    private class Kus(val text: String, val l: Float, val t: Float, val r: Float, val b: Float, val moje: Boolean = false)

    private fun slova(kusy: List<Kus>): Set<String> =
        kusy.joinToString(" ") { it.text }.lowercase().split(Regex("[^\\p{L}]+")).filter { it.length >= 3 }.toSet()

    private fun miera(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val spolu = a.count { it in b }
        return spolu.toDouble() / (a.size + b.size - spolu)
    }

    private fun podobne(a: Set<String>, b: Set<String>): Boolean = miera(a, b) >= 0.7

    /** Okamžite schová preklad na TV (pohľad sa zmenil alebo text zmizol). */
    private fun schovaj() {
        zobrazeneSlova = emptySet()
        if (zobrazeno) {
            zobrazeno = false; posledneBloky = emptyList()
            Propojeni.Vysilac.poslatBloky(emptyList(), 1000)
        }
    }

    private fun automaticky(f: org.webrtc.VideoFrame, jazyk: String, zaloha: Zaloha) {
        val now = System.currentTimeMillis()
        if (now - posl < INTERVAL_MS) return
        posl = now
        if (!Gemini.pripravene() && !Deepl.pripravene()) return
        if (!zaneprazdneny.compareAndSet(false, true)) return
        val jpeg = try { naJpeg(f) } catch (_: Throwable) { null }
        if (jpeg == null) { zaneprazdneny.set(false); return }
        Thread {
            try { okno(jpeg, jazyk, zaloha) }
            catch (_: Exception) { /* automat mlčí, chyby sa neukazujú pri každom snímku */ }
            finally { zaneprazdneny.set(false) }
        }.start()
    }

    private fun cisty(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /**
     * OCR v telefóne: vráti texty s polohou (0..1) a bitmapu, z ktorej sa dajú vzorkovať farby.
     * [volne] = jednorazový preklad (tlačidlo): bez filtrovania HUD a krátkych nápisov.
     * Bitmapu musí zavrieť volajúci.
     */
    private fun precitaj(jpeg: ByteArray, volne: Boolean): Pair<List<Kus>, android.graphics.Bitmap>? {
        val plna = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        val mala = if (plna.width > 1280) {
            val m = android.graphics.Bitmap.createScaledBitmap(plna, 1280, plna.height * 1280 / plna.width, true)
            plna.recycle(); m
        } else plna
        val w = mala.width.toFloat(); val h = mala.height.toFloat()
        ppZostava = if (volne) 40 else 14
        val vysledok = try {
            com.google.android.gms.tasks.Tasks.await(
                rozpoznavac.process(com.google.mlkit.vision.common.InputImage.fromBitmap(mala, 0)),
                6, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) { mala.recycle(); throw e }
        val oblastTit = if (Gemini.hraId == "gta6") floatArrayOf(0.17f, 0.78f, 0.82f, 0.95f) else null
        val meno = Regex("^(Jason|Lucia)\\b[:\\s]*(.*)$", RegexOption.IGNORE_CASE)
        val kusy = vysledok.textBlocks.mapNotNull { b ->
            val r = b.boundingBox ?: return@mapNotNull null
            var text = textBloku(b, mala).replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
            var moje = false
            // správa, ktorú posielam ja: pred textom je meno hráča (Jason / Lucia)
            val m = meno.find(text)
            if (!volne && m != null && m.groupValues[2].isNotBlank()) { moje = true; text = m.groupValues[2].trim() }
            if (text.count { it.isLetter() } < 3) return@mapNotNull null
            val k = Kus(text, r.left / w, r.top / h, r.right / w, r.bottom / h, moje)
            if (!volne) {
                val sx = (k.l + k.r) / 2; val sy = (k.t + k.b) / 2
                // HUD: lišta kariet hore, peniaze vpravo hore, nápovedy tlačidiel vpravo dole
                if (sy < 0.13f) return@mapNotNull null
                if (sx > 0.78f && sy < 0.22f) return@mapNotNull null
                if (sx > 0.70f && sy > 0.60f) return@mapNotNull null
                // krátky nápis iba veľkými písmenami (tlačidlo, záložka) nie je obsah
                if (text.split(' ').size <= 2 && text.none { it.isLowerCase() }) return@mapNotNull null
                // dialógové titulky dole v strede rieši bežný preklad titulkov
                if (oblastTit != null && sx in oblastTit[0]..oblastTit[2] && sy in oblastTit[1]..oblastTit[3] && k.b - k.t < 0.07f)
                    return@mapNotNull null
            }
            k
        }.sortedWith(compareBy<Kus>({ it.t }, { it.l })).take(if (volne) 40 else 14)
        return kusy to mala
    }

    /**
     * Text bloku: ML Kit našiel riadky, model PP-OCRv6 ich prečíta presnejšie (malé a tenké písmo).
     * Ak PP-OCR nie je zapnuté / model chýba, alebo si nie je istý, ostane text z ML Kitu.
     */
    @Volatile private var ppZostava = 0

    private fun textBloku(b: com.google.mlkit.vision.text.Text.TextBlock, obraz: android.graphics.Bitmap): String {
        val pp = PpOcrVolba.aktivni ?: return b.text
        return b.lines.joinToString(" ") { l ->
            val r = l.boundingBox ?: return@joinToString l.text
            if (ppZostava-- <= 0) return@joinToString l.text // poistka: čítanie nesmie spomaliť preklad
            val v = PpOcr.vyrez(obraz, r.left, r.top, r.right, r.bottom) ?: return@joinToString l.text
            val (t0, istota) = try { pp.prectiSJistotou(v) } finally { v.recycle() }
            val t = t0.trim()
            if (PpOcr.radejiMlKit(t, istota, l.text)) l.text else PpOcr.spojSMlKit(t, l.text)
        }
    }

    /** Prečíta text z obrazu (OCR v telefóne) a nechá si ho preložiť. */
    private fun okno(jpeg: ByteArray, jazyk: String, zaloha: Zaloha) {
        val ocr = precitaj(jpeg, false) ?: return
        ocr.second.recycle()
        val kusy = ocr.first

        val pismen = kusy.sumOf { k -> k.text.count { it.isLetter() } }
        if (pismen < MIN_PISMEN) {
            cakajuci = null
            prazdnych++
            if (prazdnych >= 2) schovaj()
            return
        }
        prazdnych = 0
        val sig = slova(kusy)
        val ted = System.currentTimeMillis()
        // už zobrazené: obnovovať, aby preklad na TV nevypršal (po zmene pohľadu zmizne sám do 5 s)
        if (podobne(sig, zobrazeneSlova)) {
            cakajuci = null
            if (zobrazeno && ted - poslanoKedy > OBNOVA_MS && posledneBloky.isNotEmpty()) {
                poslanoKedy = ted
                Propojeni.Vysilac.poslatBloky(posledneBloky, TRVANIE_TV_MS)
            }
            return
        }
        // obsah sa výrazne zmenil (iná správa, iný pohľad) → starý preklad hneď preč, nech nezavádza
        if (zobrazeno && miera(sig, zobrazeneSlova) < 0.3) schovaj()
        // nový obsah: počkať na druhé rovnaké čítanie (kamera sa chvíľu hýbe, OCR kolíše)
        val c = cakajuci
        if (c == null || !podobne(sig, c)) { cakajuci = sig; return }
        cakajuci = null
        synchronized(casy) {
            while (casy.isNotEmpty() && ted - casy.peekFirst() > 60_000) casy.removeFirst()
            if (casy.size >= MAX_ZA_MINUTU) return
            casy.addLast(ted)
        }
        // Gemini; keď zlyhá alebo narazí na limit (429), záložný prekladač (Google, Microsoft, ML Kit v telefóne)
        val preklady = prelozTexty(kusy.map { it.text }, jazyk, zaloha)
        Spotreba.pridaj("obrazovky")
        // vynechať to, čo model označil za zbytočné (prázdne), a to, čo sa nezmenilo (mená, názvy)
        val pary = kusy.indices.filter { preklady[it].isNotBlank() && cisty(preklady[it]) != cisty(kusy[it].text) }
            .map { kusy[it] to preklady[it] }
        zobrazeneSlova = sig
        if (pary.isEmpty()) {
            if (zobrazeno) {
                zobrazeno = false; posledneBloky = emptyList()
                Propojeni.Vysilac.poslatBloky(emptyList(), 1000)
            }
            return
        }
        val bloky = rozlozOkno(pary)
        if (Propojeni.Vysilac.poslatBloky(bloky, TRVANIE_TV_MS)) {
            zobrazeno = true; posledneBloky = bloky; poslanoKedy = System.currentTimeMillis()
        }
    }

    /**
     * Okno vedľa pôvodného textu ako v GlossaSub: svetlý panel s čiernym orámovaním a v ňom bubliny.
     * Správy, ktoré dostávam, sú vľavo (svetlosivé, biele písmo), moje vpravo (svetlomodré, biele písmo).
     */
    private fun rozlozOkno(pary: List<Pair<Kus, String>>): List<Propojeni.Vysilac.Blok> {
        val kusy = pary.map { it.first }
        val ul = kusy.minOf { it.l }; val ur = kusy.maxOf { it.r }; val ut = kusy.minOf { it.t }
        val sirka = SIRKA_OKNA
        val x = if (ul >= 1f - ur) maxOf(0.02f, ul - sirka - 0.012f)
                else minOf(1f - sirka - 0.02f, ur + 0.012f)
        val vrch = ut.coerceIn(0.08f, 0.30f)
        val okraj = 0.008f
        val vnutro = sirka - 2 * okraj
        val bubSirka = vnutro * 0.9f
        val znakovNaRiadok = (bubSirka * 1920f * 0.9f / (PISMO_PX * 0.52f)).toInt().coerceAtLeast(12)
        val vysky = pary.map { (_, t) ->
            val riadkov = Math.ceil(t.length.toDouble() / znakovNaRiadok).toInt().coerceAtLeast(1)
            (riadkov * PISMO_PX * 1.15f + 12f) / 1080f
        }
        val medzera = 0.008f
        val pata = 0.03f
        var spolu = vysky.sum() + medzera * (vysky.size - 1)
        val maxVyska = 0.84f - vrch - pata - okraj
        val mierka = if (spolu > maxVyska) maxVyska / spolu else 1f
        spolu *= mierka
        val spodok = vrch + okraj + spolu + okraj + pata
        val cierna = 0xFF000000.toInt(); val biela = 0xFFFFFFFF.toInt()
        val vysl = ArrayList<Propojeni.Vysilac.Blok>()
        // panel pod bublinami
        // tmavý polopriehľadný panel (nesvieti do očí), bez orámovania
        vysl.add(Propojeni.Vysilac.Blok(x, vrch, x + sirka, spodok, 0xB8101418.toInt(), cierna, ""))
        var y = vrch + okraj
        for ((i, par) in pary.withIndex()) {
            val v = vysky[i] * mierka
            val moje = par.first.moje
            val l = if (moje) x + okraj + (vnutro - bubSirka) else x + okraj
            // prijaté správy zelené, moje modré, biele písmo
            val pozadie = if (moje) 0xFF2F6FE0.toInt() else 0xFF1E9E48.toInt()
            vysl.add(Propojeni.Vysilac.Blok(l, y, l + bubSirka, y + v, pozadie, biela, par.second))
            y += v + medzera * mierka
        }
        vysl.add(Propojeni.Vysilac.Blok(x, spodok - pata, x + sirka, spodok - 0.004f, 0x00000000, 0xFF9AA4B8.toInt(), "SlovakCaption · Slovenčina"))
        return vysl
    }

    /**
     * Jednorazový preklad (tlačidlo).
     * [zobraz] je záloha: keď televízia nie je pripojená, text sa ukáže ako bežný titulok.
     */
    fun snimek(f: org.webrtc.VideoFrame, jazyk: String, zaloha: Zaloha, zobraz: (String) -> Unit) {
        if (!caka) return
        caka = false
        val jpeg = try { naJpeg(f) } catch (_: Throwable) { null }
        if (jpeg == null) { toast("Snímku sa nepodarilo spracovať."); return }
        Thread {
            try { spracujRucne(jpeg, jazyk, zaloha, zobraz) }
            catch (e: Exception) { toast("Preklad obrazovky zlyhal: " + (e.message ?: e.javaClass.simpleName)) }
        }.start()
    }

    /**
     * Tlačidlo „Preložiť obrazovku hneď“: OCR v telefóne nájde texty a ich polohu, preloží ich Gemini
     * (alebo záložný prekladač) a nakreslia sa na pôvodné miesto. Ak OCR nič nenájde, text s polohou
     * prečíta Gemini z obrázka.
     */
    private fun spracujRucne(jpeg: ByteArray, jazyk: String, zaloha: Zaloha, zobraz: (String) -> Unit) {
        val ocr = try { precitaj(jpeg, true) } catch (_: Exception) { null }
        if (ocr == null || ocr.first.isEmpty()) {
            ocr?.second?.recycle()
            spracuj(jpeg, jazyk, zobraz, false)
            return
        }
        val kusy = ocr.first; val bmp = ocr.second
        try {
            val texty = kusy.map { it.text }
            val preklady = prelozTexty(texty, jazyk, zaloha)
            Spotreba.pridaj("obrazovky")
            val bloky = ArrayList<Propojeni.Vysilac.Blok>()
            val citatelne = ArrayList<String>()
            for (i in kusy.indices) {
                val prekl = preklady[i]
                if (prekl.isBlank() || cisty(prekl) == cisty(kusy[i].text)) continue
                val k = kusy[i]
                val l = (k.l - 0.003f).coerceAtLeast(0f); val r = (k.r + 0.003f).coerceAtMost(1f)
                val u = (k.t - 0.004f).coerceAtLeast(0f); val d = (k.b + 0.004f).coerceAtMost(1f)
                val pozadie = farbaOkolo(bmp, l, u, r, d)
                val jas = 0.299 * ((pozadie shr 16) and 255) + 0.587 * ((pozadie shr 8) and 255) + 0.114 * (pozadie and 255)
                bloky.add(Propojeni.Vysilac.Blok(l, u, r, d, pozadie, if (jas > 140) 0xFF111111.toInt() else 0xFFFFFFFF.toInt(), prekl))
                citatelne.add(prekl)
            }
            if (bloky.isEmpty()) { toast("Na obrazovke nie je nič na preklad."); return }
            if (!Propojeni.Vysilac.poslatBloky(bloky, 20_000)) ui.post { zobraz(citatelne.joinToString("\n")) }
        } finally { bmp.recycle() }
    }

    private fun spracuj(jpeg: ByteArray, jazyk: String, zobraz: (String) -> Unit, ticho: Boolean) {
        val plna = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: throw IllegalStateException("snímku sa nepodarilo dekódovať")
        // pre Gemini stačí menší obraz (rýchlejšie), farby sa vzorkujú z plného
        val posielany = if (plna.width > 1280) {
            val m = android.graphics.Bitmap.createScaledBitmap(plna, 1280, plna.height * 1280 / plna.width, true)
            val o = ByteArrayOutputStream()
            m.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, o)
            if (m !== plna) m.recycle()
            o.toByteArray()
        } else jpeg
        val texty = Gemini.obrazokBoxy(posielany, jazyk)
        Spotreba.pridaj("obrazovky")
        if (texty.isEmpty()) {
            plna.recycle()
            if (!ticho) toast("Na obrazovke som nenašiel text na preklad.")
            return
        }
        val bloky = texty.map { t ->
            val l = (t.l - 0.003f).coerceAtLeast(0f); val r = (t.r + 0.003f).coerceAtMost(1f)
            val u = (t.t - 0.004f).coerceAtLeast(0f); val d = (t.b + 0.004f).coerceAtMost(1f)
            val pozadie = farbaOkolo(plna, l, u, r, d)
            val jas = 0.299 * ((pozadie shr 16) and 255) + 0.587 * ((pozadie shr 8) and 255) + 0.114 * (pozadie and 255)
            Propojeni.Vysilac.Blok(l, u, r, d, pozadie, if (jas > 140) 0xFF111111.toInt() else 0xFFFFFFFF.toInt(), t.text)
        }
        plna.recycle()
        val doba = if (ticho) 120_000L else 20_000L
        if (Propojeni.Vysilac.poslatBloky(bloky, doba)) {
            if (ticho) { zobrazeno = true; posledneBloky = bloky; poslanoKedy = System.currentTimeMillis() }
        } else if (!ticho) {
            // televízia nie je pripojená – aspoň zoznam prekladov ako titulok
            ui.post { zobraz(texty.joinToString("\n") { it.text }) }
        }
    }

    /** Farba pozadia: medián pixelov tesne okolo rámčeka (mimo písma), aby sa pôvodný text prekryl. */
    private fun farbaOkolo(b: android.graphics.Bitmap, l: Float, t: Float, r: Float, d: Float): Int {
        val w = b.width; val h = b.height
        val pad = maxOf(3, (w * 0.004f).toInt())
        val x0 = (l * w).toInt() - pad; val x1 = (r * w).toInt() + pad
        val y0 = (t * h).toInt() - pad; val y1 = (d * h).toInt() + pad
        val cr = ArrayList<Int>(); val cg = ArrayList<Int>(); val cb = ArrayList<Int>()
        fun bod(x: Int, y: Int) {
            val px = b.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
            cr.add((px shr 16) and 255); cg.add((px shr 8) and 255); cb.add(px and 255)
        }
        val krokX = maxOf(1, (x1 - x0) / 60); val krokY = maxOf(1, (y1 - y0) / 30)
        var x = x0
        while (x <= x1) { bod(x, y0); bod(x, y1); x += krokX }
        var y = y0
        while (y <= y1) { bod(x0, y); bod(x1, y); y += krokY }
        fun med(v: ArrayList<Int>): Int { v.sort(); return v[v.size / 2] }
        return (0xFF shl 24) or (med(cr) shl 16) or (med(cg) shl 8) or med(cb)
    }

    private fun naJpeg(f: org.webrtc.VideoFrame): ByteArray? {
        val i = f.buffer.toI420() ?: return null
        try {
            val w = i.width and 1.inv()
            val h = i.height and 1.inv()
            val nv = ByteArray(w * h * 3 / 2)
            val y = i.dataY.duplicate()
            for (r in 0 until h) { y.position(r * i.strideY); y.get(nv, r * w, w) }
            val u = i.dataU.duplicate(); val v = i.dataV.duplicate()
            var p = w * h
            for (r in 0 until h / 2) for (c in 0 until w / 2) {
                nv[p++] = v.get(r * i.strideV + c)
                nv[p++] = u.get(r * i.strideU + c)
            }
            val out = ByteArrayOutputStream()
            YuvImage(nv, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 80, out)
            return out.toByteArray()
        } finally {
            i.release()
        }
    }
}
