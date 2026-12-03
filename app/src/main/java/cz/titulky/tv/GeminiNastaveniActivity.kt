package cz.titulky.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView

/** Nastavenia prekladu (Gemini), hry a dabingu – prehľadné sekcie v modro-čiernom vzhľade. */
class GeminiNastaveniActivity : Activity() {

    private var vysledokRef: TextView? = null

    private val KOD_EXPORT = 7101
    private val KOD_IMPORT = 7102
    private val KOD_BALICEK = 7103

    private fun spustiExport() {
        val i = android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(android.content.Intent.EXTRA_TITLE, "slovakcaption-preklady.json")
        }
        startActivityForResult(i, KOD_EXPORT)
    }

    private fun spustiImport() {
        val i = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, KOD_IMPORT)
    }

    private fun spustiBalicek() {
        val i = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, KOD_BALICEK)
    }

    private fun nazovSuboru(uri: android.net.Uri): String {
        var n = "balicek.json"
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cur ->
                val idx = cur.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cur.moveToFirst()) n = cur.getString(idx)
            }
        }
        return n
    }

    /** Z .pak (RE Engine) vyrobí balíček: používateľ vyberie jazyk, akým hrá, a názov hry. */
    private fun importujPak(bajty: ByteArray, prednazov: String) {
        Thread {
            val v = try { RePak.nacitaj(bajty) } catch (e: Exception) {
                runOnUiThread { vysledokRef?.text = "Súbor sa nepodarilo prečítať: " + (e.message ?: "") }
                return@Thread
            }
            // preklad modu býva v anglickom slote; zdroj = jazyk s plným pôvodným textom, okrem "en"
            val kandidati = v.jazyky.entries
                .filter { it.key != "en" && it.value >= (v.pocetViet / 3).coerceAtLeast(20) }
                .sortedByDescending { it.value }
                .map { it.key }
            runOnUiThread {
                if (!v.jazyky.containsKey("en")) { vysledokRef?.text = "V súbore nie je preklad v anglickom slote, zatiaľ ho neviem použiť."; return@runOnUiThread }
                if (kandidati.isEmpty()) { vysledokRef?.text = "V súbore nie sú iné jazyky na napárovanie."; return@runOnUiThread }
                dialogPak(v, kandidati, prednazov)
            }
        }.start()
    }

    private fun dialogPak(v: RePak.Vysledok, kandidati: List<String>, prednazov: String) {
        val c = this
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; val p = Tema.dp(c, 16); setPadding(p, p, p, 0) }
        box.addView(Tema.text(c, "Názov hry (uvidíš ho v zozname):", 13f, Tema.SLABY))
        val nazov = Tema.pole(c, prednazov.replace('_', ' ').trim().ifBlank { "Hra" })
        box.addView(nazov)
        box.addView(Tema.text(c, "Akým jazykom hráš hru na PS5? (titulky na obrazovke)", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 12), 0, 0) })
        val popisky = kandidati.map { (RePak.NAZVY[it] ?: it) + " (" + (v.jazyky[it] ?: 0) + " viet)" }
        val vyber = Tema.spinner(c).apply { adapter = Tema.adapter(c, popisky); setSelection(0) }
        box.addView(vyber)
        AlertDialog.Builder(c)
            .setTitle("Pridať titulky z hry")
            .setView(box)
            .setPositiveButton("Vytvoriť balíček") { _, _ ->
                val zdroj = kandidati[vyber.selectedItemPosition]
                vysledokRef?.text = "Vytváram balíček..."
                Thread {
                    val mapa = RePak.dvojice(v, zdroj, "en")
                    val msg = if (mapa.isEmpty()) "Nenašli sa dvojice (skús iný jazyk)."
                    else { val n = Kniznica.pridajMapu(c, nazov.text.toString().trim().ifBlank { "Hra" }, mapa)
                        "Balíček pridaný: " + n + " viet (" + (RePak.NAZVY[zdroj] ?: zdroj) + " → preklad). Je nastavený ako aktívny." }
                    runOnUiThread { vysledokRef?.text = msg; obnov() }
                }.start()
            }
            .setNegativeButton("Zrušiť", null)
            .show()
    }

    private fun obnov() { recreate() }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        val msg = try {
            if (requestCode == KOD_EXPORT) {
                contentResolver.openOutputStream(uri)?.use { it.write(Gemini.exportuj().toByteArray(Charsets.UTF_8)) }
                "Exportované."
            } else if (requestCode == KOD_IMPORT) {
                val txt = contentResolver.openInputStream(uri)!!.use { String(it.readBytes(), Charsets.UTF_8) }
                "Importovaných záznamov: " + Gemini.importuj(txt)
            } else if (requestCode == KOD_BALICEK) {
                val bajty = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                val meno = nazovSuboru(uri)
                if (bajty.size >= 4 && bajty[0].toInt() == 'K'.code && bajty[1].toInt() == 'P'.code &&
                    bajty[2].toInt() == 'K'.code && bajty[3].toInt() == 'A'.code) {
                    importujPak(bajty, meno.removeSuffix(".pak").substringBefore('.'))
                    "Čítam súbor hry..."
                } else {
                    val n = Kniznica.pridajJson(this, meno, String(bajty, Charsets.UTF_8))
                    "Balíček pridaný: " + n + " viet. Appka ho už používa offline."
                }
            } else return
        } catch (e: Exception) { "Chyba: " + (e.message ?: e.javaClass.simpleName) }
        vysledokRef?.text = msg
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = this
        Gemini.init(this)
        Dabing.init(this)
        Deepl.init(this)
        val nast = Nastaveni(this)
        window.statusBarColor = Tema.POZADIE2
        window.navigationBarColor = Tema.POZADIE

        val koren = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            val p = Tema.dp(c, 16)
            setPadding(p, Tema.dp(c, 28), p, p * 2)
        }
        fun popis(t: String) = Tema.text(c, t, 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 12), 0, Tema.dp(c, 2)) }

        koren.addView(Tema.text(c, "Nastavenia", 28f, Color.WHITE, true))

        // ---- Preklad
        koren.addView(Tema.nadpisSekcie(c, "Preklad"))
        val prekl = Tema.kartaBox(c)
        prekl.addView(popis("Čím prekladať (titulky aj preklad obrazovky)"))
        val prekladac = Tema.spinner(c).apply {
            adapter = Tema.adapter(c, listOf(
                "Automaticky (Gemini, pri chybe DeepL)",
                "Len Gemini",
                "Len DeepL",
                "Len bezplatné (Google, Microsoft, telefón)"))
            setSelection(Deepl.rezim)
        }
        prekl.addView(prekladac)
        prekl.addView(Tema.text(c, "Pri každej voľbe sa na konci použijú bezplatné prekladače, ak vybraný zlyhá.", 12f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })
        val prepinac = Tema.prepinac(c, "Používať Gemini preklad", Gemini.zapnute) {}
        prekl.addView(prepinac, Tema.lp(c, 12))
        prekl.addView(popis("Gemini API kľúč (aistudio.google.com/apikey)"))
        val klic = Tema.pole(c, Gemini.klic, heslo = true); prekl.addView(klic)
        prekl.addView(popis("Model Gemini"))
        val model = Tema.pole(c, Gemini.model); prekl.addView(model)
        prekl.addView(popis("DeepL API kľúč (deepl.com/pro-api → DeepL API Free, 500 000 znakov mesačne zadarmo)"))
        val deeplKlic = Tema.pole(c, Deepl.klic, heslo = true); prekl.addView(deeplKlic)
        koren.addView(prekl, Tema.lp(c))

        // ---- Čítanie textu
        koren.addView(Tema.nadpisSekcie(c, "Čítanie textu z obrazu"))
        val citanie = Tema.kartaBox(c)
        val ppZap = Tema.prepinac(c, "Presnejšie čítanie (PP-OCR)", PpOcrVolba.zapnute(c)) {}
        citanie.addView(ppZap)
        citanie.addView(Tema.text(c,
            "ML Kit nájde riadky a model PP-OCRv6 ich prečíta presnejšie, najmä malé a tenké písmo. Platí pre titulky aj preklad obrazovky. Zaberie trochu viac času a pamäte; ak model v aplikácii chýba, číta sa ako doteraz.",
            12f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })
        PrekladObrazovky.init(c)
        val rychly = Tema.prepinac(c, "Rýchly preklad obrazovky (DeepL najprv)", PrekladObrazovky.rychly) {}
        citanie.addView(rychly, Tema.lp(c, 12))
        citanie.addView(Tema.text(c,
            "Ak je zadaný kľúč DeepL, preklad obrazovky sa skúsi najprv ním (je rýchlejší) a Gemini príde na rad pri chybe. Gemini lepšie vynecháva zbytočné nápisy (mapa, tlačidlá).",
            12f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })
        koren.addView(citanie, Tema.lp(c))

        // ---- Hra
        koren.addView(Tema.nadpisSekcie(c, "Hra"))
        val hra = Tema.kartaBox(c)
        hra.addView(popis("Vybraná hra (kontext prekladu, mená ktoré sa neprekladajú)"))
        val nazvy = listOf("Iná hra (všeobecne)") + Hry.vsetky.map { it.title }
        val hraSpinner = Tema.spinner(c).apply {
            adapter = Tema.adapter(c, nazvy)
            val i = Hry.vsetky.indexOfFirst { it.id == Gemini.hraId }
            setSelection(if (i >= 0) i + 1 else 0)
        }
        hra.addView(hraSpinner)
        hra.addView(popis("Vlastné poznámky (nepovinné, napr. „postavu X preklad ako ženu“)"))
        val poznamky = Tema.pole(c, Gemini.poznamky, viac = true); hra.addView(poznamky)
        koren.addView(hra, Tema.lp(c))

        // ---- Čo prekladať
        koren.addView(Tema.nadpisSekcie(c, "Čo prekladať"))
        val co = Tema.kartaBox(c)
        val dialogy = Tema.prepinac(c, "Dialógy (titulky)", nast.dialogy) {}
        co.addView(dialogy)
        val napovedy = Tema.prepinac(c, "Nápovedy a úlohy", nast.napovedy) {}
        co.addView(napovedy, Tema.lp(c, 10))
        co.addView(Tema.text(c, "Nápovedy a úlohy sa v hre zobrazujú žltým textom.", 12f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })
        koren.addView(co, Tema.lp(c))

        // ---- Dabing
        koren.addView(Tema.nadpisSekcie(c, "Dabing"))
        val dab = Tema.kartaBox(c)
        dab.addView(popis("Zdroj hlasu (prehráva sa v telefóne alebo v slúchadlách)"))
        val rezim = Tema.spinner(c).apply {
            adapter = Tema.adapter(c,
                listOf("Vypnuté (len titulky)", "Gemini hlas", "ElevenLabs hlas", "Hlas z telefónu (zadarmo)"))
            setSelection(Dabing.rezim.coerceIn(0, 3))
        }
        dab.addView(rezim)
        val zalohaTel = Tema.prepinac(c, "Pri chybe online hlasu prepnúť na hlas z telefónu", Dabing.zalohaTelefon) {}
        dab.addView(zalohaTel, Tema.lp(c, 10))
        dab.addView(popis("Výber hlasu"))
        val hlasVolba = Tema.spinner(c).apply {
            adapter = Tema.adapter(c,
                listOf("Podľa postavy (každá má svoj hlas)", "Vždy ženský", "Vždy mužský"))
            setSelection(Dabing.hlasVolba.coerceIn(0, 2))
        }
        dab.addView(hlasVolba)
        dab.addView(Tema.text(c, "Pri voľbe „Podľa postavy“ dostane každé meno stály hlas. Riadky bez mena číta rozprávač.", 12f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, 0) })

        val hlasitostText = popis("Hlasitosť: " + Dabing.hlasitost + " %")
        dab.addView(hlasitostText)
        val seek = SeekBar(c).apply {
            max = 100; progress = Dabing.hlasitost
            progressTintList = ColorStateList.valueOf(Tema.AKCENT)
            thumbTintList = ColorStateList.valueOf(Tema.AKCENT2)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, z: Boolean) { hlasitostText.text = "Hlasitosť: $p %" }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        dab.addView(seek)
        val prerusit = Tema.prepinac(c, "Nový riadok preruší predchádzajúci", Dabing.prerusit) {}
        dab.addView(prerusit, Tema.lp(c, 12))

        dab.addView(popis("Model Gemini hlasu"))
        val ttsModel = Tema.pole(c, Dabing.ttsModel); dab.addView(ttsModel)
        dab.addView(popis("ElevenLabs API kľúč"))
        val elKlic = Tema.pole(c, Dabing.elevenKlic, heslo = true); dab.addView(elKlic)
        dab.addView(popis("ElevenLabs ID ženského hlasu"))
        val elZena = Tema.pole(c, Dabing.elevenHlasZena); dab.addView(elZena)
        dab.addView(popis("ElevenLabs ID mužského hlasu"))
        val elMuz = Tema.pole(c, Dabing.elevenHlasMuz); dab.addView(elMuz)
        dab.addView(popis("Hlasy postáv ručne (každý riadok: Postava=Hlas, napr. Jason=Charon; pri ElevenLabs ID hlasu; pri hlase z telefónu výška hlasu, napr. Jason=0.8)"))
        val rucne = Tema.pole(c, Dabing.rucneHlasy, viac = true); dab.addView(rucne)
        koren.addView(dab, Tema.lp(c))

        // ---- Akcie
        val vysledok: TextView = Tema.text(c, "", 14f, Tema.AKCENT2).apply { setPadding(0, Tema.dp(c, 12), 0, 0) }
        fun ulozVsetko() {
            Gemini.zapnute = prepinac.isChecked
            PpOcrVolba.zapni(c, ppZap.isChecked)
            PrekladObrazovky.rychly = rychly.isChecked
            Gemini.klic = klic.text.toString()
            Deepl.klic = deeplKlic.text.toString()
            Deepl.rezim = prekladac.selectedItemPosition
            Dabing.zalohaTelefon = zalohaTel.isChecked
            Gemini.model = model.text.toString()
            val novaHra = if (hraSpinner.selectedItemPosition == 0) "" else Hry.vsetky[hraSpinner.selectedItemPosition - 1].id
            if (novaHra != Gemini.hraId) Dabing.zabudniHlasy()
            Gemini.hraId = novaHra
            Gemini.poznamky = poznamky.text.toString()
            nast.dialogy = dialogy.isChecked
            nast.napovedy = napovedy.isChecked
            Dabing.rezim = rezim.selectedItemPosition
            Dabing.hlasVolba = hlasVolba.selectedItemPosition
            Dabing.hlasitost = seek.progress
            Dabing.prerusit = prerusit.isChecked
            Dabing.ttsModel = ttsModel.text.toString()
            Dabing.elevenKlic = elKlic.text.toString()
            Dabing.elevenHlasZena = elZena.text.toString()
            Dabing.elevenHlasMuz = elMuz.text.toString()
            Dabing.rucneHlasy = rucne.text.toString()
        }
        koren.addView(Tema.nadpisSekcie(c, "Akcie"))
        koren.addView(Tema.tlacidlo(c, "Uložiť", true) { ulozVsetko(); vysledok.text = "Uložené." }, Tema.lp(c))
        koren.addView(Tema.tlacidlo(c, "Otestovať preklad", false) {
            ulozVsetko(); vysledok.text = "Testujem..."
            val jazyk = nast.jazykNeboCs
            Thread {
                val riadky = ArrayList<String>()
                if (Gemini.klic.isNotBlank()) riadky.add(
                    try { "Gemini funguje (" + jazyk + "): " + Gemini.test(jazyk) }
                    catch (e: Exception) { "Gemini chyba: " + (e.message ?: e.javaClass.simpleName) })
                if (Deepl.klic.isNotBlank()) riadky.add(
                    try { "DeepL funguje (" + jazyk + "): " + Deepl.test(jazyk) }
                    catch (e: Exception) { "DeepL chyba: " + (e.message ?: e.javaClass.simpleName) })
                if (riadky.isEmpty()) riadky.add("Zadaj Gemini alebo DeepL API kľúč.")
                val v = riadky.joinToString("\n")
                runOnUiThread { vysledok.text = v }
            }.start()
        }, Tema.lp(c, 10))
        koren.addView(Tema.tlacidlo(c, "Otestovať dabing", false) {
            ulozVsetko()
            if (Dabing.rezim == Dabing.VYPNUTE) { vysledok.text = "Dabing je vypnutý."; return@tlacidlo }
            vysledok.text = "Generujem hlas..."
            Thread {
                val v = try { Dabing.test(); "Dabing prehraný." }
                catch (e: Exception) { "Chyba: " + (e.message ?: e.javaClass.simpleName) }
                runOnUiThread { vysledok.text = v }
            }.start()
        }, Tema.lp(c, 10))
        koren.addView(Tema.tlacidlo(c, "Vymazať pamäť prekladov", false) {
            Gemini.vymazPamet(); vysledok.text = "Pamäť vymazaná."
        }, Tema.lp(c, 10))
        koren.addView(Tema.tlacidlo(c, "Vymazať uložené hlasy (" + (Dabing.velkostHlasov() / 1024) + " kB)", false) {
            Dabing.vymazHlasy(); vysledok.text = "Uložené hlasy vymazané."
        }, Tema.lp(c, 10))
        koren.addView(Tema.text(c, ZalohaPamate.stav(c), 12f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 10), 0, 0) })
        koren.addView(Tema.tlacidlo(c, "Zálohovať pamäť teraz (Dokumenty)", false) {
            vysledok.text = "Zálohujem..."
            Thread {
                val v = try { ZalohaPamate.zalohuj(c, true) } catch (e: Exception) { "Chyba: " + (e.message ?: e.javaClass.simpleName) }
                runOnUiThread { vysledok.text = v }
            }.start()
        }, Tema.lp(c, 10))
        koren.addView(Tema.tlacidlo(c, "Exportovať pamäť prekladov", false) {
            Gemini.uloz()
            spustiExport()
        }, Tema.lp(c, 10))
        koren.addView(Tema.tlacidlo(c, "Importovať pamäť prekladov", false) {
            spustiImport()
        }, Tema.lp(c, 10))
        Kniznica.init(c)
        koren.addView(Tema.nadpisSekcie(c, "Titulky / balíčky hier (offline)"))
        val baliky = Tema.kartaBox(c)
        val balZap = Tema.prepinac(c, "Používať offline balíčky", Kniznica.zapnute) { Kniznica.zapnute = it }
        baliky.addView(balZap)
        baliky.addView(Tema.text(c, "Vyber hru, ktorú hráš. Použijú sa len jej titulky; čo je v balíčku, sa neprekladá cez AI.", 12f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 6), 0, Tema.dp(c, 6)) })
        val zoznam = Kniznica.zoznam()
        if (zoznam.isEmpty()) {
            baliky.addView(Tema.text(c, "Zatiaľ žiadny balíček.", 13f, Tema.SLABY))
        } else {
            for (b in zoznam) {
                val jeAkt = b.subor == Kniznica.aktivny
                val riadok = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(0, Tema.dp(c, 6), 0, Tema.dp(c, 6)) }
                val titul = Tema.text(c, (if (jeAkt) "● " else "○ ") + b.nazov + "  (" + b.mapa.size + ")", 14f, if (jeAkt) Tema.TEXT else Tema.SLABY)
                riadok.addView(titul, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                riadok.addView(Tema.tlacidlo(c, if (jeAkt) "aktívna" else "vybrať", false) { Kniznica.aktivny = b.subor; obnov() })
                riadok.addView(Tema.tlacidlo(c, "zmazať", false) {
                    AlertDialog.Builder(c).setMessage("Zmazať balíček „" + b.nazov + "\"?")
                        .setNegativeButton("Nie", null)
                        .setPositiveButton("Zmazať") { _, _ -> Kniznica.odstran(b.subor); obnov() }.show()
                })
                baliky.addView(riadok)
            }
            baliky.addView(Tema.tlacidlo(c, "Žiadna hra (len AI preklad)", false) { Kniznica.aktivny = ""; obnov() }, Tema.lp(c, 6))
        }
        koren.addView(baliky, Tema.lp(c))
        koren.addView(Tema.tlacidlo(c, "Pridať titulky (súbor .pak alebo .json)", true) { spustiBalicek() }, Tema.lp(c, 10))

        koren.addView(Tema.nadpisSekcie(c, "Využitie"))
        for (r in Spotreba.riadky()) koren.addView(Tema.text(c, r, 14f, Tema.SLABY))
        koren.addView(Tema.tlacidlo(c, "Vynulovať počítadlá", false) { Spotreba.vynuluj(); vysledok.text = "Počítadlá vynulované." }, Tema.lp(c, 10))
        koren.addView(vysledok)
        vysledokRef = vysledok

        setContentView(ScrollView(c).apply { background = Tema.pozadie(); addView(koren) })
    }
}
