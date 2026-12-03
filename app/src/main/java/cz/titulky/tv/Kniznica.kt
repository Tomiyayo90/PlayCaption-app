package cz.titulky.tv

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Offline balíčky prekladov (knižnica). Hotové preklady hry sa berú z vlastného súboru,
 * takže sa nevolá žiadny prekladač (Gemini, DeepL) ani internet. Hľadá sa podľa textu titulku.
 *
 * Každý balíček je pre jednu hru a má svoj názov. V zozname si vyberieš, ktorý balíček je
 * aktívny (ktorú hru hráš) — použije sa vždy len ten jeden, takže pri GTA sa nečítajú titulky
 * z inej hry. Balíček pridáš v Nastaveniach (súbor .json alebo .pak z hry na RE Engine);
 * appka si ho skopíruje k sebe a používa ho sama.
 *
 * Formát .json balíčka:
 *   {"nazov":"Resident Evil 2", "preklady": {"Save your game":"Ulož si hru", ...}}
 * (funguje aj plochý {en: sk} alebo {"items":[{"en":..,"sk":..}]}).
 */
object Kniznica {
    class Balik(val subor: String, val nazov: String, val mapa: HashMap<String, String>)

    private var dir: File? = null
    private var prefs: android.content.SharedPreferences? = null
    private val baliky = ArrayList<Balik>()
    @Volatile private var nacitane = false

    @Synchronized
    fun init(c: Context) {
        if (dir != null) return
        val app = c.applicationContext
        prefs = app.getSharedPreferences("kniznica", Context.MODE_PRIVATE)
        dir = File(app.filesDir, "balicky").apply { mkdirs() }
        Spotreba.init(app)
        nacitajVsetky()
    }

    var zapnute: Boolean
        get() = prefs?.getBoolean("zapnute", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("zapnute", v)?.apply() }

    /** Súbor aktívneho balíčka (ktorú hru hráš). Prázdne = žiadny (prekladá len AI). */
    var aktivny: String
        get() = prefs?.getString("aktivny", "") ?: ""
        set(v) { prefs?.edit()?.putString("aktivny", v)?.apply() }

    fun pocetBalikov(): Int = baliky.size
    fun zoznam(): List<Balik> = baliky.toList()
    fun aktivnyNazov(): String = baliky.firstOrNull { it.subor == aktivny }?.nazov ?: ""

    fun stav(c: Context): String {
        if (!nacitane) init(c)
        if (baliky.isEmpty()) return "Žiadny balíček. Pridaj súbor s prekladmi (.json alebo .pak z hry) a vyber, pre ktorú hru platí."
        val akt = aktivny
        return "Nahrané balíčky:\n" + baliky.joinToString("\n") {
            (if (it.subor == akt) "● " else "○ ") + it.nazov + " — " + it.mapa.size + " viet"
        } + "\n\nAktívny: " + (aktivnyNazov().ifBlank { "žiadny (prekladá len AI)" })
    }

    /** Normalizácia pre porovnanie: malé písmená, len písmená a číslice, jedna medzera.
     *  Tým sa zmestia aj drobné rozdiely z OCR (čiarka, veľké písmeno, dve medzery). */
    private fun norm(t: String): String {
        val sb = StringBuilder(t.length)
        var medzera = false
        for (ch in t.lowercase()) {
            if (ch.isLetterOrDigit()) { if (medzera && sb.isNotEmpty()) sb.append(' '); medzera = false; sb.append(ch) }
            else medzera = true
        }
        return sb.toString()
    }

    /** Nájde hotový preklad v aktívnom balíčku, alebo null. */
    fun najdi(text: String): String? {
        if (!zapnute) return null
        val akt = aktivny
        if (akt.isBlank()) return null
        val b = baliky.firstOrNull { it.subor == akt } ?: return null
        val k = norm(text)
        if (k.length < 2) return null
        return b.mapa[k]?.also { Spotreba.pridaj("balicek"); pripocitaj("hit_" + akt, 1) }
    }

    // ---- štatistika pre každú hru: koľko viet z offline balíčka a koľko cez AI ----
    fun statOffline(subor: String): Int = prefs?.getInt("hit_" + subor, 0) ?: 0
    fun statAi(subor: String): Int = prefs?.getInt("ai_" + subor, 0) ?: 0

    private fun pripocitaj(kluc: String, kolko: Int) {
        val p = prefs ?: return
        p.edit().putInt(kluc, p.getInt(kluc, 0) + kolko).apply()
    }

    /** Zavolá sa, keď sa veta nenašla v balíčku a preložila sa cez AI (ráta sa k aktívnej hre). */
    fun aiPouzity(pocet: Int = 1) {
        val a = aktivny
        if (a.isNotBlank() && pocet > 0) pripocitaj("ai_" + a, pocet)
    }

    fun vynulujStat(subor: String) { prefs?.edit()?.remove("hit_" + subor)?.remove("ai_" + subor)?.apply() }

    @Synchronized
    private fun nacitajVsetky() {
        baliky.clear()
        dir?.listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
            runCatching { baliky.add(rozober(f.name, f.readText(Charsets.UTF_8))) }
        }
        nacitane = true
    }

    /** Pridá balíček z JSON textu. Vráti počet viet. */
    @Synchronized
    fun pridajJson(c: Context, nazovSuboru: String, obsah: String): Int {
        if (dir == null) init(c)
        val subor = bezpecnyNazov(nazovSuboru)
        val b = rozober(subor, obsah)
        File(dir, subor).writeText(obsah, Charsets.UTF_8)
        nacitajVsetky()
        if (aktivny.isBlank()) aktivny = subor
        return b.mapa.size
    }

    /** Uloží balíček postavený z dvojíc (napr. z .pak). Vráti počet viet. */
    @Synchronized
    fun pridajMapu(c: Context, nazovHry: String, mapa: Map<String, String>): Int {
        if (dir == null) init(c)
        val o = JSONObject()
        o.put("nazov", nazovHry)
        val p = JSONObject()
        for ((k, v) in mapa) p.put(k, v)
        o.put("preklady", p)
        val subor = bezpecnyNazov(nazovHry + "-" + System.currentTimeMillis() + ".json")
        File(dir, subor).writeText(o.toString(), Charsets.UTF_8)
        nacitajVsetky()
        aktivny = subor
        return mapa.size
    }

    @Synchronized
    fun odstran(subor: String) {
        File(dir, subor).delete()
        if (aktivny == subor) aktivny = ""
        nacitajVsetky()
    }

    @Synchronized
    fun odstranitVsetky() {
        dir?.listFiles()?.forEach { it.delete() }
        baliky.clear()
        aktivny = ""
    }

    private fun bezpecnyNazov(n: String): String {
        var m = n.substringAfterLast('/').substringAfterLast('\\').ifBlank { "balicek" }
        if (!m.endsWith(".json")) m += ".json"
        return m.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    private fun rozober(subor: String, obsah: String): Balik {
        val o = JSONObject(obsah)
        val nazov = o.optString("nazov", "").ifBlank { subor.removeSuffix(".json") }
        val mapa = HashMap<String, String>()
        fun vloz(en: String?, sk: String?) {
            if (en.isNullOrBlank() || sk.isNullOrBlank()) return
            mapa[norm(en)] = sk.trim()
        }
        when {
            o.has("items") -> {
                val pole = o.getJSONArray("items")
                for (i in 0 until pole.length()) {
                    val r = pole.getJSONObject(i)
                    val sk = r.optString("sk", if (r.has("cs")) r.optString("cs") else r.optString("preklad"))
                    vloz(r.optString("en", r.optString("original")), sk)
                }
            }
            o.has("preklady") -> {
                val p = o.getJSONObject("preklady")
                val kluce = p.keys()
                while (kluce.hasNext()) { val en = kluce.next(); vloz(en, p.optString(en)) }
            }
            else -> {
                val kluce = o.keys()
                while (kluce.hasNext()) { val en = kluce.next(); if (en != "nazov" && en != "hra") vloz(en, o.optString(en)) }
            }
        }
        if (mapa.isEmpty()) throw IllegalStateException("V súbore nie sú žiadne preklady.")
        return Balik(subor, nazov, mapa)
    }
}
