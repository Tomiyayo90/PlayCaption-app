package cz.titulky.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

/** Domovská obrazovka na telefóne (modro-čierny vzhľad). Pripojenie konzoly zostáva v MainActivity. */
class DomovActivity : Activity() {
    private lateinit var koren: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Tema.POZADIE2
        window.navigationBarColor = Tema.POZADIE
        Gemini.init(this)
        koren = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = Tema.dp(this@DomovActivity, 16)
            setPadding(p, Tema.dp(this@DomovActivity, 28), p, p * 2)
        }
        setContentView(ScrollView(this).apply {
            background = Tema.pozadie()
            isFillViewport = true
            addView(koren)
        })
    }

    override fun onResume() {
        super.onResume()
        vykresli()
        ponukniObnovu()
    }

    private val KOD_OBNOVA = 7201
    private var obnovaDialog = false

    /** Po novej inštalácii (prázdna pamäť) ponúknuť obnovenie zálohy z Dokumentov. */
    private fun ponukniObnovu() {
        if (obnovaDialog || !ZalohaPamate.maPonuknut(this)) return
        obnovaDialog = true
        AlertDialog.Builder(this)
            .setTitle("Obnoviť zálohu prekladov?")
            .setMessage("Pamäť prekladov je prázdna. Ak si mal zálohu (Dokumenty → SlovakCaption → slovakcaption-zaloha.json), môžeš ju teraz obnoviť. Ušetríš tým prekladanie už preložených viet.")
            .setPositiveButton("Vybrať zálohu") { _, _ ->
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                runCatching {
                    i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                        android.provider.DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", "primary:Documents/SlovakCaption"))
                }
                try { startActivityForResult(i, KOD_OBNOVA) }
                catch (_: android.content.ActivityNotFoundException) { Toast.makeText(this, "Výber súboru nie je dostupný.", Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("Nie, začať odznova") { _, _ -> ZalohaPamate.otazkaHotova(this) }
            .setOnDismissListener { obnovaDialog = false }
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != KOD_OBNOVA || resultCode != RESULT_OK || uri == null) return
        val msg = try {
            val txt = contentResolver.openInputStream(uri)!!.use { String(it.readBytes(), Charsets.UTF_8) }
            val n = Gemini.importuj(txt)
            ZalohaPamate.otazkaHotova(this)
            "Obnovených prekladov: $n"
        } catch (e: Exception) { "Zálohu sa nepodarilo načítať: " + (e.message ?: e.javaClass.simpleName) }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        vykresli()
    }

    private fun vykresli() {
        val c = this
        koren.removeAllViews()
        val jazyk = Nastaveni(c).jazykNeboCs
        Deepl.init(c)
        val kluc = (Gemini.klic.isNotBlank() && Gemini.zapnute) || Deepl.pripravene()
        val dabingZap = Dabing.rezim != Dabing.VYPNUTE

        koren.addView(Tema.text(c, "SlovakCaption", 30f, Color.WHITE, true))
        koren.addView(Tema.text(c, "PS5 · " + jazykNazov(jazyk), 14f, Tema.SLABY))

        val sparovane = RemotePlayUdaje(c).sparovano || XboxUcet.konzole(c) != null
        val pripravene = kluc && sparovane
        val start = Tema.kartaBox(c, Tema.AKCENT).apply { setPadding(Tema.dp(c, 20), Tema.dp(c, 20), Tema.dp(c, 20), Tema.dp(c, 20)) }
        start.addView(Tema.text(c,
            when {
                !sparovane -> "Najprv spáruj PS5"
                !kluc -> "Chýba kľúč prekladača (Gemini alebo DeepL)"
                else -> "Všetko pripravené"
            }, 13f, if (pripravene) Tema.OK else Tema.CHYBA, true))
        start.addView(Tema.text(c, "Hrať", 28f, Color.WHITE, true))
        start.addView(Tema.text(c, "Pripojí PS5 a spustí preklad titulkov. Stačí zapnúť hru.", 14f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, Tema.dp(c, 14)) })
        start.addView(Tema.tlacidlo(c, "▶  Hrať", true) {
            // bez spárovanej konzoly sa najprv otvorí pripojenie
            if (sparovane) startActivity(Intent(c, TelefonActivity::class.java))
            else startActivity(Intent(c, MainActivity::class.java))
        })
        koren.addView(start, Tema.lp(c, 20))
        koren.addView(Tema.tlacidlo(c, "🔌  Pripojenie a nastavenia", false) {
            startActivity(Intent(c, MainActivity::class.java))
        }, Tema.lp(c, 12))

        koren.addView(Tema.nadpisSekcie(c, "Rýchle akcie"))
        val dab = Tema.kartaBox(c)
        dab.addView(Tema.prepinac(c, "Dabing (hlas v slúchadlách)", dabingZap) { zap ->
            if (zap != (Dabing.rezim != Dabing.VYPNUTE)) Dabing.prepni()
            vykresli()
        })
        dab.addView(Tema.text(c, if (dabingZap) "Zapnuté: titulky + hlas" else "Vypnuté: len titulky na TV", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })
        koren.addView(dab, Tema.lp(c))

        // offline titulky: výber hry, ktorú práve hráš (z nahratých balíčkov)
        Kniznica.init(c)
        val offline = Kniznica.zoznam()
        val offK = Tema.kartaBox(c)
        offK.addView(Tema.text(c, "Offline titulky hry", 13f, Tema.SLABY))
        offK.addView(Tema.text(c, Kniznica.aktivnyNazov().ifBlank { "Žiadna (prekladá AI)" }, 17f, Color.WHITE, true))
        if (offline.isNotEmpty()) {
            offK.addView(Tema.text(c, "Vyber hru, ktorú hráš:", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 8), 0, 0) })
            for (b in offline) {
                val jeAkt = b.subor == Kniznica.aktivny
                offK.addView(Tema.tlacidlo(c, (if (jeAkt) "●  " else "") + b.nazov, jeAkt) { Kniznica.aktivny = b.subor; vykresli() }, Tema.lp(c, 6))
            }
            offK.addView(Tema.tlacidlo(c, "Žiadna (len AI preklad)", false) { Kniznica.aktivny = ""; vykresli() }, Tema.lp(c, 6))
        } else {
            offK.addView(Tema.text(c, "Zatiaľ si nenahral žiadnu hru.", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })
        }
        offK.addView(Tema.tlacidlo(c, "Nahrať titulky", true) { startActivity(Intent(c, TitulkyActivity::class.java)) }, Tema.lp(c, 10))
        koren.addView(offK, Tema.lp(c, 12))

        val hra = Tema.kartaBox(c)
        hra.addView(Tema.text(c, "Hra", 13f, Tema.SLABY))
        hra.addView(Tema.text(c, Gemini.nazovHry(), 17f, Color.WHITE, true))
        hra.addView(Tema.text(c, "Kontext prekladu a mená postáv sa berú podľa hry.", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 2), 0, Tema.dp(c, 12)) })
        hra.addView(Tema.tlacidlo(c, "Vybrať hru", false) { vyberHru() })
        if (Gemini.hraId == "gta6") {
            hra.addView(Tema.tlacidlo(c, "Nastaviť oblasť titulkov pre GTA 6", false) {
                OblastTitulku.rucne = true
                OblastTitulku.oblast = floatArrayOf(0.21f, 0.80f, 0.78f, 0.935f)
                OblastTitulku.uloz(c)
                Toast.makeText(c, "Oblasť titulkov pre GTA 6 nastavená", Toast.LENGTH_SHORT).show()
            }, Tema.lp(c, 10))
        }
        koren.addView(hra, Tema.lp(c, 12))

        PrekladObrazovky.init(c)
        val aut = Tema.kartaBox(c)
        aut.addView(Tema.prepinac(c, "Automaticky prekladať text na obrazovke", PrekladObrazovky.automat) { PrekladObrazovky.automat = it })
        aut.addView(Tema.text(c, "Menu, ciele misií, mobil v hre. Preloží sa samo, keď sa obraz zastaví. Každý preklad je jedno volanie Gemini.", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })
        koren.addView(aut, Tema.lp(c, 12))
        koren.addView(Tema.tlacidlo(c, "Preložiť obrazovku hneď (menu, ciele, mobil v hre)", false) {
            PrekladObrazovky.spusti(c)
        }, Tema.lp(c, 12))
        koren.addView(Tema.tlacidlo(c, "Stmaviť obrazovku (šetrí batériu)", false) {
            startActivity(Intent(c, StmavenieActivity::class.java))
        }, Tema.lp(c, 12))

        koren.addView(Tema.nadpisSekcie(c, "Stav"))
        val stav = Tema.kartaBox(c)
        fun riadok(t: String, ok: Boolean) {
            val r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Tema.dp(c, 6), 0, Tema.dp(c, 6)) }
            r.addView(Tema.bodka(c, if (ok) Tema.OK else Tema.SLABY))
            r.addView(Tema.text(c, t, 15f))
            stav.addView(r)
        }
        riadok("Preklad (Gemini / DeepL)", kluc)
        riadok("Dabing", dabingZap)
        riadok("Pamäť prekladov: " + Gemini.pocetVPameti() + " viet", Gemini.pocetVPameti() > 0)
        // zostávajúci čas vývojárskeho režimu LG (po vypršaní aplikácia na TV prestane fungovať)
        val lgId = TvProfily.aktivniId
        if (lgId != null) {
            val cas = runCatching { LgDevUloziste(c).cas(lgId) }.getOrNull()
            if (cas != null) {
                val z = cas.zbyva(System.currentTimeMillis())
                val h = z / 3600
                val text = if (z <= 0) "LG vývojársky režim vypršal – obnov ho v LG aplikácii (Developer Mode)"
                           else "LG vývojársky režim: zostáva ${h} h" + if (h < 12) " – čoskoro obnov" else ""
                riadok(text, z > 12 * 3600)
            }
        }
        koren.addView(stav, Tema.lp(c))

        koren.addView(Tema.nadpisSekcie(c, "Využitie"))
        val sp = Tema.kartaBox(c)
        for (r in Spotreba.riadky()) sp.addView(Tema.text(c, r, 14f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 3), 0, Tema.dp(c, 3)) })
        koren.addView(sp, Tema.lp(c))

        koren.addView(Tema.tlacidlo(c, "⚙  Nastavenia prekladu a dabingu", false) {
            startActivity(Intent(c, GeminiNastaveniActivity::class.java))
        }, Tema.lp(c, 20))
    }

    private fun vyberHru() {
        val nazvy = (listOf("Iná hra (všeobecne)") + Hry.vsetky.map { it.title }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Vybrať hru")
            .setItems(nazvy) { _, i ->
                val nova = if (i == 0) "" else Hry.vsetky[i - 1].id
                if (nova != Gemini.hraId) Dabing.zabudniHlasy()
                Gemini.hraId = nova
                vykresli()
            }
            .show()
    }

    private fun jazykNazov(k: String) = when (k) {
        "sk" -> "Slovenčina"; "cs" -> "Čeština"; "de" -> "Nemčina"; "pl" -> "Poľština"
        "fr" -> "Francúzština"; "es" -> "Španielčina"; "it" -> "Taliančina"; else -> k
    }
}
