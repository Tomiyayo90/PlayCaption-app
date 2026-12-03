package cz.titulky.tv

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * Čítanie prekladov z hier na RE Engine (Resident Evil 2/3/4/7/8, DMC5, MH Rise...).
 * Formát .pak (KPKA) obsahuje textové súbory .msg (GMSG). Reťazce sú zakódované pevným XORom
 * (verejne známy formát, nie tajná ochrana). Prepísané z pôvodného importéra do Kotlinu.
 *
 * Mod zvyčajne vloží preklad do anglického slotu ("en"); ostatné jazyky zostanú pôvodné.
 * Takže z jedného modu dostaneš dvojicu: pôvodný jazyk (napr. nemčina) → preklad (v slote en).
 */
object RePak {
    val JAZYKY = listOf(
        "ja","en","fr","it","de","es","ru","pl","nl","pt","pt-BR","ko",
        "zh-Hant","zh-Hans","fi","sv","da","no","cs","hu","sk","ar","tr",
        "bg","el","ro","th","uk","vi","id","fiction","hi","es-419")

    val NAZVY = mapOf(
        "en" to "Angličtina","de" to "Nemčina","fr" to "Francúzština","es" to "Španielčina",
        "it" to "Taliančina","pl" to "Poľština","ru" to "Ruština","pt-BR" to "Portugalčina (BR)",
        "ja" to "Japončina","ko" to "Kórejčina","zh-Hans" to "Čínština (zjedn.)","zh-Hant" to "Čínština (trad.)",
        "ar" to "Arabčina","th" to "Thajčina","cs" to "Čeština","sk" to "Slovenčina","hu" to "Maďarčina",
        "nl" to "Holandčina","tr" to "Turečtina","es-419" to "Španielčina (LA)")

    private val KEY = intArrayOf(0xcf,0xce,0xfb,0xf8,0xec,0x0a,0x33,0x66,0x93,0xa9,0x1d,0x93,0x50,0x39,0x5f,0x09)

    /** Jeden riadok textu: názov a texty podľa jazyka. */
    class Riadok(val texty: HashMap<String, String>)

    class Vysledok(val riadky: List<Riadok>, val pocetViet: Int, val jazyky: Map<String, Int>, val preskocene: Int)

    private fun u32(b: ByteBuffer, o: Int) = b.getInt(o).toLong() and 0xFFFFFFFFL
    private fun u64(b: ByteBuffer, o: Int) = b.getLong(o)

    /** Rozbalí celý .pak a vráti všetky textové riadky. */
    fun nacitaj(pak: ByteArray): Vysledok {
        if (pak.size < 16 || pak[0].toInt() != 'K'.code || pak[1].toInt() != 'P'.code ||
            pak[2].toInt() != 'K'.code || pak[3].toInt() != 'A'.code)
            throw IllegalStateException("Toto nie je RE Engine .pak súbor (chýba hlavička KPKA).")
        val b = ByteBuffer.wrap(pak).order(ByteOrder.LITTLE_ENDIAN)
        if (pak[4].toInt() != 4) throw IllegalStateException("Nepodporovaná verzia .pak (" + pak[4].toInt() + "). Podporovaná je 4.")
        val fileCount = u32(b, 8).toInt()
        val riadky = ArrayList<Riadok>()
        val pocty = HashMap<String, Int>()
        var preskocene = 0
        for (i in 0 until fileCount) {
            val o = 16 + i * 48
            if (o + 48 > pak.size) break
            val offset = u64(b, o + 8).toInt()
            val compSize = u64(b, o + 16).toInt()
            val attr = (u64(b, o + 32) and 0xfL).toInt()
            if (offset < 0 || offset + compSize > pak.size) { preskocene++; continue }
            var data = pak.copyOfRange(offset, offset + compSize)
            try {
                if (attr == 1) data = inflateRaw(data)
                else if (attr != 0) { preskocene++; continue } // zstd nepodporujeme
                if (data.size < 8 || data[4].toInt() != 'G'.code || data[5].toInt() != 'M'.code ||
                    data[6].toInt() != 'S'.code || data[7].toInt() != 'G'.code) continue
                for (r in parseMsg(data)) {
                    riadky.add(r)
                    for (lang in r.texty.keys) pocty[lang] = (pocty[lang] ?: 0) + 1
                }
            } catch (_: Exception) { preskocene++ }
        }
        return Vysledok(riadky, riadky.size, pocty, preskocene)
    }

    private fun inflateRaw(data: ByteArray): ByteArray {
        val inf = Inflater(true)
        inf.setInput(data)
        val out = java.io.ByteArrayOutputStream(data.size * 4)
        val buf = ByteArray(16384)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
        }
        inf.end()
        return out.toByteArray()
    }

    private fun parseMsg(bArr: ByteArray): List<Riadok> {
        val b = ByteBuffer.wrap(bArr).order(ByteOrder.LITTLE_ENDIAN)
        val entryCount = u32(b, 0x10).toInt()
        val langCount = u32(b, 0x18).toInt()
        val dataOffset = u64(b, 0x20).toInt()
        if (dataOffset <= 0 || dataOffset > bArr.size) return emptyList()
        val full = bArr.copyOf()
        var prev = 0
        for (i in dataOffset until bArr.size) {
            val cur = bArr[i].toInt() and 0xff
            full[i] = (cur xor prev xor KEY[(i - dataOffset) and 15]).toByte()
            prev = cur
        }
        val fb = ByteBuffer.wrap(full).order(ByteOrder.LITTLE_ENDIAN)
        fun readStr(off: Int): String {
            if (off < 0 || off + 1 >= full.size) return ""
            val sb = StringBuilder()
            var p = off
            while (p + 1 < full.size) {
                val c = (full[p].toInt() and 0xff) or ((full[p + 1].toInt() and 0xff) shl 8)
                if (c == 0) break
                sb.append(c.toChar()); p += 2
            }
            return sb.toString()
        }
        val out = ArrayList<Riadok>(entryCount)
        for (e in 0 until entryCount) {
            val eo = u64(b, 0x48 + e * 8).toInt()
            if (eo < 0 || eo + 40 + langCount * 8 > full.size) continue
            val texty = HashMap<String, String>()
            for (l in 0 until langCount) {
                val t = readStr(u64(fb, eo + 40 + l * 8).toInt())
                if (t.isNotEmpty() && !t.contains("#Rejected#")) {
                    val lang = if (l < JAZYKY.size) JAZYKY[l] else "lang$l"
                    texty[lang] = t
                }
            }
            if (texty.isNotEmpty()) out.add(Riadok(texty))
        }
        return out
    }

    /** Odstráni riadiace značky (<TIME ...>, <COLOR ...>) a zbytočné medzery. */
    fun ocisti(t: String): String =
        t.replace(Regex("<[^>]*>"), " ").replace("\r", " ").replace("\n", " ")
            .replace(Regex("\\s+"), " ").trim()

    /**
     * Postaví dvojice zdroj → preklad. Preklad je v [prekladovySlot] (zvyčajne "en"),
     * zdroj je jazyk, akým sa hrá na obrazovke (napr. "de").
     */
    fun dvojice(v: Vysledok, zdroj: String, prekladovySlot: String): LinkedHashMap<String, String> {
        val mapa = LinkedHashMap<String, String>()
        for (r in v.riadky) {
            val s = ocisti(r.texty[zdroj] ?: "")
            val p = ocisti(r.texty[prekladovySlot] ?: "")
            if (s.length >= 2 && p.isNotEmpty() && !s.equals(p, true)) mapa[s] = p
        }
        return mapa
    }
}
