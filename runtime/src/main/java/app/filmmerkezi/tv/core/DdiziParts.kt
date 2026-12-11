package app.filmmerkezi.tv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document

internal object DdiziParts {
    private val label = Regex("""([1-9]\d?)\s*\.?\s*parca""")
    private val framePath = Regex("""/player/oynat/[a-f0-9]{24,64}/?""")

    private fun number(text: String) = label.matchEntire(TextKey.fold(text))?.groupValues?.get(1)?.toInt()

    fun pages(site: SiteSpec, doc: Document, canonical: String): List<String>? {
        if (EpisodePages.ddiziEpisodeId(site, canonical) == null) return null
        val menu = doc.select(".parts a")
        if (menu.none { number(it.text())?.let { n -> n > 1 } == true }) return null
        val count = menu.size
        if (count !in 2..12 || menu.map { number(it.text()) }.toSet() != (1..count).toSet()) invalid()
        val first = menu.single { number(it.text()) == 1 }
        if (!first.hasClass("active") || first.hasAttr("href")) invalid()
        val base = canonical.toHttpUrl().newBuilder().query(null).fragment(null).build()
        return (2..count).map { n ->
            val link = menu.single { number(it.text()) == n }
            val page = site.catalogUrl(link.attr("href"), canonical)?.toHttpUrl() ?: invalid()
            val expected = base.encodedPath.trimEnd('/') + "/$n"
            if (page.encodedPath != expected || page.query != null || link.hasClass("active")) invalid()
            page.toString()
        }
    }

    fun frame(site: SiteSpec, doc: Document, page: String, part: Int): String {
        if (doc.select(".parts a.active").singleOrNull()?.let { number(it.text()) } != part) invalid()
        return frames(site, doc, page).singleOrNull() ?: invalid()
    }

    fun frames(site: SiteSpec, doc: Document, page: String): List<String> =
        doc.select(".video-g iframe, #content iframe").mapNotNull { iframe ->
            val address = listOf("data-litespeed-src", "data-frame-src", "data-src", "src")
                .firstNotNullOfOrNull { iframe.attr(it).takeIf(String::isNotBlank) } ?: return@mapNotNull null
            site.catalogUrl(address, page)?.takeIf {
                val url = it.toHttpUrl()
                url.query == null && framePath.matches(url.encodedPath)
            }
        }.distinct()

    private fun invalid(): Nothing = throw DataFailure(FailureKind.PARSE, "Bölümün parça sırası doğrulanamadı", "episode-parts")
}
