package app.filmmerkezi.tv.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object P015VidmolyIdentity {
    private val hosts = setOf("vidmoly.biz", "vidmoly.me", "vidmoly.net", "vidmoly.to")
    private val embedPath = Regex("""^/embed-([a-z0-9]{8,32})\.html$""")

    fun validate(option: SourceOption, frameUrl: String, body: String, mediaUrl: String) {
        if (option.content.siteId != "p015") return
        val source = option.url.toHttpUrlOrNull() ?: return
        if (source.host != "www.filmifullizle.news" || source.encodedPath != "/smplayer/embed2.php") return

        val frame = frameUrl.toHttpUrlOrNull() ?: return
        if (frame.host !in hosts) return

        val originalUrl = source.queryParameter("vid")?.toHttpUrlOrNull()
            ?: throw DataFailure(FailureKind.PARSE, "Vidmoly özgün kaynak kimliği bulunamadı", "identity")
        if (originalUrl.host !in hosts) return
        val originalId = embedPath.matchEntire(originalUrl.encodedPath)?.groupValues?.get(1)
            ?: throw DataFailure(FailureKind.PARSE, "Vidmoly özgün kaynak kimliği geçersiz", "identity")
        val activeId = embedPath.matchEntire(frame.encodedPath)?.groupValues?.get(1)
            ?: throw DataFailure(FailureKind.PARSE, "Vidmoly etkin kaynak kimliği geçersiz", "identity")

        if (HtmlData.document(body, frameUrl).getElementById("vplayer") == null)
            throw DataFailure(FailureKind.PARSE, "Vidmoly etkin oynatıcı bulunamadı", "identity")

        val mediaPath = mediaUrl.toHttpUrlOrNull()?.encodedPath
            ?: throw DataFailure(FailureKind.PARSE, "Vidmoly medya adresi geçersiz", "identity")
        fun hasId(id: String) = Regex("/${Regex.escape(id)}(?:_|/)").containsMatchIn(mediaPath)
        if (hasId(activeId)) return

        val declaredId = runCatching {
            Literals.after(body, """\bvar\s+file_code\s*=\s*""") as? String
        }.getOrNull()
        if (declaredId != activeId || !hasId(originalId))
            throw DataFailure(FailureKind.PARSE, "Vidmoly medya kimliği eşleşmedi", "identity")
    }
}
