package app.filmmerkezi.tv.core

import okhttp3.HttpUrl.Companion.toHttpUrl

data class WebRequest(val url: String, val referer: String = "", val method: String = "GET",
    val fields: Map<String, String> = emptyMap(), val body: String? = null, val headers: Map<String, String> = emptyMap(),
    val timeoutMs: Long = 12000, val byteLimit: Int = 2 * 1024 * 1024)
data class WebResponse(val url: String, val body: String, val code: Int = 200, val headers: Map<String, String> = emptyMap())
interface WebTransport { suspend fun request(request: WebRequest): WebResponse }

fun publicUrl(value:String, base:String?=null):String? = runCatching {
    val clean=value.trim().replace("\\/","/")
    if(clean.isBlank() || clean.startsWith("#"))return null
    val u=if(base==null) clean.toHttpUrl() else base.toHttpUrl().resolve(clean) ?: return null
    if(u.username.isNotEmpty() || u.password.isNotEmpty()) return null
    val h=u.host.lowercase()
    if(h=="localhost" || h=="::1" || h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") ||
        Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(h)) return null
    u.toString()
}.getOrNull()
