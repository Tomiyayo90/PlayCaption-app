package cz.titulky.tv

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.text.DateFormat
import java.util.Date

/**
 * Automatická záloha pamäte prekladov do verejnej zložky Dokumenty/SlovakCaption.
 * Súbor v Dokumentoch prežije odinštalovanie aplikácie. Po novej inštalácii ho vyberieš
 * v Domov → „Obnoviť zálohu“ (Android dovolí novej inštalácii súbor len otvoriť cez výber).
 * Záloha sa nikdy neprepíše prázdnou pamäťou. Kľúče (Gemini, DeepL, ElevenLabs) sa nezálohujú.
 */
object ZalohaPamate {
    private const val NAZOV = "slovakcaption-zaloha.json"
    private const val PRIECINOK = "Documents/SlovakCaption/"
    private const val MIN_ODSTUP_MS = 5 * 60_000L

    @Volatile private var posledne = 0L

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("zaloha", Context.MODE_PRIVATE)

    /** Urobí zálohu; vráti krátku správu. Bez `vynut` najviac raz za 5 minút. */
    @Synchronized
    fun zalohuj(c: Context, vynut: Boolean = false): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "Záloha vyžaduje Android 10 alebo novší."
        val ted = System.currentTimeMillis()
        if (!vynut && ted - posledne < MIN_ODSTUP_MS) return "Záloha už nedávno prebehla."
        if (Gemini.pocetVPameti() == 0) return "Pamäť prekladov je prázdna, nie je čo zálohovať."
        val app = c.applicationContext
        val bajty = Gemini.exportuj().toByteArray(Charsets.UTF_8)
        val res = app.contentResolver
        val p = prefs(app)
        var uri: Uri? = p.getString("uri", null)?.let { Uri.parse(it) }
        var zapisane = false
        if (uri != null) {
            zapisane = runCatching {
                res.openOutputStream(uri!!, "wt")?.use { it.write(bajty) } != null
            }.getOrDefault(false)
        }
        if (!zapisane) {
            val hodnoty = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, NAZOV)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(MediaStore.MediaColumns.RELATIVE_PATH, PRIECINOK)
            }
            uri = runCatching { res.insert(MediaStore.Files.getContentUri("external"), hodnoty) }.getOrNull()
            zapisane = uri != null && runCatching {
                res.openOutputStream(uri!!, "wt")?.use { it.write(bajty) } != null
            }.getOrDefault(false)
            if (zapisane) p.edit().putString("uri", uri.toString()).apply()
        }
        if (!zapisane) return "Zálohu sa nepodarilo uložiť."
        posledne = ted
        p.edit().putLong("cas", ted).putInt("pocet", Gemini.pocetVPameti()).apply()
        return "Záloha uložená (" + Gemini.pocetVPameti() + " prekladov) do Dokumenty/SlovakCaption."
    }

    /** Text o poslednej zálohe do nastavení. */
    fun stav(c: Context): String {
        val p = prefs(c)
        val cas = p.getLong("cas", 0)
        return if (cas == 0L) "Záloha zatiaľ nebola urobená. Robí sa sama pri ukladaní prekladov."
        else "Posledná záloha: " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(cas)) +
            " (" + p.getInt("pocet", 0) + " prekladov) · Dokumenty/SlovakCaption"
    }

    /** Má sa po novej inštalácii ponúknuť obnovenie? (pamäť je prázdna a ešte sa nepýtalo) */
    fun maPonuknut(c: Context): Boolean =
        Gemini.pocetVPameti() == 0 && !prefs(c).getBoolean("otazkaHotova", false)

    fun otazkaHotova(c: Context) { prefs(c).edit().putBoolean("otazkaHotova", true).apply() }
}
