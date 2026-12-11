package app.filmmerkezi.addon

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Element
import java.util.Collections
import java.util.IdentityHashMap

/** Reads the JSON carried by the site's Next.js HTML without executing page scripts. */
internal class SinetopyaPageData(page: Element) {
    private val rows = linkedMapOf<String, Any>()
    private val reference = Regex("""[$]L?([a-f0-9]+)(?::([a-zA-Z0-9_:-]+))?""")

    init {
        val push = Regex("""^\s*self\.__next_f\.push\((\[.*])\);?\s*$""", RegexOption.DOT_MATCHES_ALL)
        val wire = buildString {
            for (script in page.select("script")) {
                val match = push.matchEntire(script.data()) ?: continue
                val args = runCatching { JSONArray(match.groupValues[1]) }.getOrNull() ?: continue
                if (args.optInt(0) == 1 && args.opt(1) is String) append(args.getString(1))
            }
        }
        // React Flight text record lengths count UTF-8 bytes, including Turkish text.
        val bytes = wire.toByteArray(Charsets.UTF_8)
        var start = 0
        while (start < bytes.size) {
            if (bytes[start] == 10.toByte() || bytes[start] == 13.toByte()) {
                start++
                continue
            }
            val colon = (start until minOf(start + 16, bytes.size)).firstOrNull { bytes[it] == 58.toByte() } ?: break
            val key = bytes.decodeToString(start, colon)
            val body = colon + 1
            if (body == bytes.size) break
            if (bytes[body] == 84.toByte()) {
                val comma = (body + 1 until minOf(body + 10, bytes.size)).firstOrNull { bytes[it] == 44.toByte() } ?: break
                val length = bytes.decodeToString(body + 1, comma).toIntOrNull(16) ?: break
                if (length < 0 || length > bytes.size - comma - 1) break
                start = comma + 1 + length
                rows[key] = bytes.decodeToString(comma + 1, start)
            } else {
                var end = body
                while (end < bytes.size && bytes[end] != 10.toByte()) end++
                if (bytes[body].toInt().toChar() in setOf('{', '[', '"')) {
                    runCatching { JSONTokener(bytes.decodeToString(body, end)).nextValue() }
                        .getOrNull()?.let { rows[key] = it }
                }
                start = end
            }
        }
    }

    fun dereference(value: Any?, depth: Int = 0): Any? {
        if (value !is String || depth >= 24) return value
        val match = reference.matchEntire(value) ?: return value
        var result = rows[match.groupValues[1]] ?: return value
        for (part in match.groupValues[2].split(':').filter(String::isNotEmpty)) {
            result = when (val node = dereference(result, depth + 1)) {
                is JSONObject -> node.opt(part)
                is JSONArray -> node.opt(if (part == "props" && node.optString(0) == "$") 3 else part.toIntOrNull() ?: -1)
                else -> null
            } ?: return null
        }
        return if (result == value) result else dereference(result, depth + 1)
    }

    fun objects(root: Iterable<Any?> = rows.values): List<JSONObject> {
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val found = mutableListOf<JSONObject>()
        fun visit(value: Any?, depth: Int) {
            if (depth >= 60 || seen.size >= 60_000) return
            when (val node = dereference(value)) {
                is JSONObject -> if (seen.add(node)) {
                    found.add(node)
                    node.keys().forEach { visit(node.opt(it), depth + 1) }
                }
                is JSONArray -> if (seen.add(node)) {
                    for (index in 0 until node.length()) visit(node.opt(index), depth + 1)
                }
            }
        }
        root.forEach { visit(it, 0) }
        return found
    }
}
