package cz.titulky.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Samostatná stránka: offline balíčky titulkov pre jednotlivé hry.
 * Nahráš súbor (.pak z hry alebo .json), vyberieš, ktorú hru hráš, a vidíš štatistiku
 * (koľko viet sa vzalo z offline balíčka a koľko sa preložilo cez AI).
 */
class TitulkyActivity : Activity() {
    private val KOD_BALICEK = 7103
    private var vysledokRef: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Tema.POZADIE2
        window.navigationBarColor = Tema.POZADIE
        Kniznica.init(this)
        vykresli()
    }

    override fun onResume() { super.onResume(); vykresli() }

    private fun vykresli() {
        val c = this
        val koren = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            val p = Tema.dp(c, 16); setPadding(p, Tema.dp(c, 24), p, p * 2)
        }
        koren.addView(Tema.text(c, "Titulky hier (offline)", 22f, android.graphics.Color.WHITE, true))
        koren.addView(Tema.text(c, "Nahraj preklad hry a vyber, ktorú hru hráš. Čo je v balíčku, sa neprekladá cez AI – je to zadarmo a rýchle.", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 4), 0, Tema.dp(c, 14)) })

        val karta = Tema.kartaBox(c)
        karta.addView(Tema.prepinac(c, "Používať offline balíčky", Kniznica.zapnute) { Kniznica.zapnute = it })
        koren.addView(karta, Tema.lp(c))

        val zoznam = Kniznica.zoznam()
        if (zoznam.isEmpty()) {
            koren.addView(Tema.text(c, "Zatiaľ si nenahral žiadnu hru.", 14f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 14), 0, 0) })
        } else {
            koren.addView(Tema.nadpisSekcie(c, "Nahrané hry"))
            for (b in zoznam) {
                val jeAkt = b.subor == Kniznica.aktivny
                val karta2 = Tema.kartaBox(c)
                val hlava = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                hlava.addView(Tema.text(c, (if (jeAkt) "● " else "○ ") + b.nazov, 17f, if (jeAkt) Tema.TEXT else Tema.SLABY, true),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                hlava.addView(Tema.tlacidlo(c, if (jeAkt) "hrá sa" else "vybrať", jeAkt) { Kniznica.aktivny = b.subor; vykresli() })
                karta2.addView(hlava)
                val off = Kniznica.statOffline(b.subor); val ai = Kniznica.statAi(b.subor); val spolu = off + ai
                val percento = if (spolu > 0) (off * 100 / spolu) else 0
                karta2.addView(Tema.text(c, b.mapa.size.toString() + " viet v balíčku", 13f, Tema.SLABY).apply { setPadding(0, Tema.dp(c, 6), 0, 0) })
                karta2.addView(Tema.text(c, "Z balíčka (zadarmo): " + off + "  ·  Cez AI: " + ai +
                    (if (spolu > 0) "   →  ušetrené " + percento + " %" else ""), 13f, Tema.AKCENT2).apply { setPadding(0, Tema.dp(c, 2), 0, 0) })
                val tlacidla = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Tema.dp(c, 8), 0, 0) }
                tlacidla.addView(Tema.tlacidlo(c, "Vynulovať štatistiku", false) { Kniznica.vynulujStat(b.subor); vykresli() })
                tlacidla.addView(Tema.tlacidlo(c, "Zmazať", false) {
                    AlertDialog.Builder(c).setMessage("Zmazať balíček „" + b.nazov + "\"?")
                        .setNegativeButton("Nie", null)
                        .setPositiveButton("Zmazať") { _, _ -> Kniznica.odstran(b.subor); vykresli() }.show()
                }, Tema.lp(c).apply { leftMargin = Tema.dp(c, 8) })
                karta2.addView(tlacidla)
                koren.addView(karta2, Tema.lp(c, 10))
            }
            koren.addView(Tema.tlacidlo(c, "Žiadna hra (prekladať len cez AI)", false) { Kniznica.aktivny = ""; vykresli() }, Tema.lp(c, 10))
        }

        koren.addView(Tema.tlacidlo(c, "Pridať titulky (súbor .pak alebo .json)", true) { spustiBalicek() }, Tema.lp(c, 16))
        val vysledok = Tema.text(c, "", 14f, Tema.AKCENT2).apply { setPadding(0, Tema.dp(c, 12), 0, 0) }
        koren.addView(vysledok); vysledokRef = vysledok

        setContentView(ScrollView(c).apply { background = Tema.pozadie(); isFillViewport = true; addView(koren) })
    }

    private fun spustiBalicek() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        try { startActivityForResult(i, KOD_BALICEK) }
        catch (_: android.content.ActivityNotFoundException) { vysledokRef?.text = "Výber súboru nie je dostupný." }
    }

    private fun nazovSuboru(uri: Uri): String {
        var n = "balicek.json"
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cur ->
                val idx = cur.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cur.moveToFirst()) n = cur.getString(idx)
            }
        }
        return n
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != KOD_BALICEK || resultCode != RESULT_OK || uri == null) return
        try {
            val bajty = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            val meno = nazovSuboru(uri)
            if (bajty.size >= 4 && bajty[0].toInt() == 'K'.code && bajty[1].toInt() == 'P'.code &&
                bajty[2].toInt() == 'K'.code && bajty[3].toInt() == 'A'.code) {
                vysledokRef?.text = "Čítam súbor hry..."
                importujPak(bajty, meno.removeSuffix(".pak").substringBefore('.'))
            } else {
                val n = Kniznica.pridajJson(this, meno, String(bajty, Charsets.UTF_8))
                vysledokRef?.text = "Balíček pridaný: " + n + " viet."; vykresli()
            }
        } catch (e: Exception) { vysledokRef?.text = "Chyba: " + (e.message ?: e.javaClass.simpleName) }
    }

    private fun importujPak(bajty: ByteArray, prednazov: String) {
        Thread {
            val v = try { RePak.nacitaj(bajty) } catch (e: Exception) {
                runOnUiThread { vysledokRef?.text = "Súbor sa nepodarilo prečítať: " + (e.message ?: "") }
                return@Thread
            }
            val kandidati = v.jazyky.entries
                .filter { it.key != "en" && it.value >= (v.pocetViet / 3).coerceAtLeast(20) }
                .sortedByDescending { it.value }.map { it.key }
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
                        "Hotovo: " + n + " viet (" + (RePak.NAZVY[zdroj] ?: zdroj) + " → preklad). Hra je nastavená ako aktívna." }
                    runOnUiThread { vysledokRef?.text = msg; vykresli() }
                }.start()
            }
            .setNegativeButton("Zrušiť", null)
            .show()
    }
}
