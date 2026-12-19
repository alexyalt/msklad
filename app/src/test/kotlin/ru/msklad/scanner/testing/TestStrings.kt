package ru.msklad.scanner.testing

import org.w3c.dom.Element
import ru.msklad.scanner.AppText
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Подписи для JVM-тестов: читает те же строки, что и приложение, из res/values/strings.xml.
 * Нужна коду, который берёт подписи через AppText.get (data/api-слой): на JVM Android-ресурсов нет.
 */
object TestStrings {

    private var installed = false

    fun install() {
        if (installed) return
        val strings = load()
        AppText.useResolver { id, args ->
            val template = strings[id] ?: error("в strings.xml нет ресурса с id=$id")
            if (args.isEmpty()) template else String.format(Locale.ROOT, template, *args)
        }
        installed = true
    }

    private fun load(): Map<Int, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsFile())
        val nodes = doc.getElementsByTagName("string")
        val byName = HashMap<String, String>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as Element
            byName[e.getAttribute("name")] = unescape(e.textContent.orEmpty())
        }
        val byId = HashMap<Int, String>()
        val fields = Class.forName("ru.msklad.scanner.R\$string").fields
        for (f in fields) byId[f.getInt(null)] = byName[f.name] ?: ""
        return byId
    }

    private fun stringsFile(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            for (rel in listOf("src/main/res/values/strings.xml", "app/src/main/res/values/strings.xml")) {
                val f = File(dir, rel)
                if (f.isFile) return f
            }
            dir = dir.parentFile
        }
        error("strings.xml не найден: тесты должны запускаться из папки проекта")
    }

    /** Android в strings.xml понимает \n, \', \" и \uXXXX; здесь то же самое для JVM. */
    private fun unescape(raw: String): String {
        if (!raw.contains('\\')) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '\\' || i + 1 >= raw.length) {
                out.append(c)
                i++
                continue
            }
            when (val n = raw[i + 1]) {
                'n' -> { out.append('\n'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                '\'' -> { out.append('\''); i += 2 }
                '"' -> { out.append('"'); i += 2 }
                '\\' -> { out.append('\\'); i += 2 }
                'u' -> { out.append(raw.substring(i + 2, i + 6).toInt(16).toChar()); i += 6 }
                else -> { out.append(n); i += 2 }
            }
        }
        return out.toString()
    }
}
