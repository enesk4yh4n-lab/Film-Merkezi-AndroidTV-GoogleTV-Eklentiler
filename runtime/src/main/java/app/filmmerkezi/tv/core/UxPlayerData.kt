package app.filmmerkezi.tv.core

import org.json.JSONArray

/** Reads the player's data envelope without evaluating downloaded JavaScript. */
internal object UxPlayerData {
    fun decode(body: String): String {
        if (body.length > 512 * 1024) invalid()
        if (Regex("\\b(?:const|let|var)\\s+playerConfig\\s*=\\s*\\{").containsMatchIn(body)) return body
        if (!body.contains("atob(s.split('').reverse().join(''))") || !body.contains("document.write")) invalid()
        val values = Regex("""\bvar\s+\w+\s*=\s*\w+\("([A-Za-z0-9+/=]*)"\)""")
            .findAll(body).take(4).map { Literals.b64(it.groupValues[1].reversed()) }.toList()
        if (values.size != 3 || !values[0].startsWith("U2FsdGVkX1") || values[1].length !in 8..128 || values[2].isNotEmpty()) invalid()
        val markerStart = Regex("""\bvar\s+\w+\s*=\s*\[""").find(body) ?: invalid()
        val marker = (Literals.read(body, markerStart.range.last).value as? JSONArray)?.values()
            ?.joinToString("") { it as? String ?: invalid() } ?: invalid()
        if (marker.length !in 1..80) invalid()
        return try { Literals.aesPassword(values[0], values[1]).replace(marker, "") }
        catch (e: DataFailure) { throw e }
        catch (e: Exception) { throw DataFailure(FailureKind.PARSE, "UXPlayer yayın verisi çözülemedi", "uxplayer", cause=e) }
    }
    private fun invalid(): Nothing = throw DataFailure(FailureKind.PARSE, "UXPlayer veri biçimi tanınmadı", "uxplayer")
}
