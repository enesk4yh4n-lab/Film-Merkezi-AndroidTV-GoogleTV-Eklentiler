package app.filmmerkezi.tv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** CanlıDizi publishes show cards as categories and episode posts as separate entries. */
internal class CanliDiziCatalog(private val site: SiteSpec) {
    private val seriesPath = Regex("^/kategori/(?:[a-z0-9-]+/)*[a-z0-9-]+/?$")
    private val postPath = Regex("^/[a-z0-9-]+\\.html$")
    private val episodePath = Regex("-\\d+-bolum(?:-|\\.)")
    private val episodeNumber = Regex("""(?:(\d+)\s*\.?\s*sezon\s*)?(\d+)\s*\.?\s*bölüm\b""", RegexOption.IGNORE_CASE)
    private val titleYear = Regex("""\((18\d{2}|19\d{2}|20\d{2})\)""")
    private val year = Regex("""\b(18\d{2}|19\d{2}|20\d{2})\b""")
    private val rating = Regex("""(?:IMDb\s*:\s*)?(\d{1,2}(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
    private val imdbId = Regex("""^https://(?:www\.)?imdb\.com/title/(tt\d{7,12})(?:/.*)?$""")
    private val seasonHeading = Regex("""\s+son bölüm(?:\s+izle)?$""", RegexOption.IGNORE_CASE)

    fun main(body: String, url: String): Pair<Document, Element> {
        val doc = HtmlData.document(body, url)
        return doc to (doc.selectFirst("main#main-content")
            ?: throw DataFailure(FailureKind.PARSE, "CanlıDizi içerik alanı bulunamadı", "catalog"))
    }

    private fun seriesAddress(raw: String, page: String) = site.catalogUrl(raw, page)
        ?.toHttpUrl()?.takeIf { seriesPath.matches(it.encodedPath) && it.query == null }
        ?.let { it.newBuilder().encodedPath(it.encodedPath.trimEnd('/')).build().toString() }

    private fun postAddress(raw: String, page: String) = site.catalogUrl(raw, page)
        ?.takeIf { it.toHttpUrl().query == null && postPath.matches(it.toHttpUrl().encodedPath) }

    private fun metadata(scope: Element, key: String): String = scope.select(".dizimeta").firstOrNull {
        TextKey.fold(it.text().trimEnd(':', ' ')) == key
    }?.let { label -> label.parent()?.text()?.substringAfter(label.text())?.trim() }.orEmpty()

    private fun score(value: String) = rating.find(value)?.groupValues?.get(1)?.replace(',', '.')
        ?.toDoubleOrNull()?.takeIf { it in 0.0..10.0 }

    private fun tags(value: String) = value.split(',').map(TextKey::clean).filter(String::isNotBlank).distinct()

    private fun poster(scope: Element, page: String): String {
        val img = scope.selectFirst(".cat-img img, .dizi_thumb img, .poster img, img") ?: return ""
        return CatalogPosters.image(img, page).ifBlank { publicUrl(img.attr("data-wpfc-original-src"), page).orEmpty() }
    }

    private fun show(node: Element, link: Element, page: String): Card? {
        val url = seriesAddress(link.attr("href"), page) ?: return null
        val title = TextKey.clean(link.text())
        if (title.isBlank()) return null
        val publishedYear = year.find(metadata(node, "yapim yili"))?.value?.toIntOrNull()
            ?: node.selectFirst(".episode-name")?.text()?.takeIf(year::matches)?.toIntOrNull()
        val score = score(node.selectFirst(".imdbp, .label-imdb")?.text().orEmpty()
            .ifBlank { node.selectFirst(".episode-date")?.text()?.takeIf { it.startsWith("IMDb", true) }.orEmpty() })
        return Card(ContentRef(site.id, url, ContentKind.SERIES), title, poster(node, page), publishedYear,
            score, genres = tags(metadata(node, "tur")))
    }

    fun list(body: String, url: String, index: Int = 1): CatalogPage {
        val (_, content) = main(body, url)
        val shows = content.select(".single-item, .list-series .episode-box").mapNotNull { node ->
            node.selectFirst(".categorytitle a[href], .serie-name a[href]")?.let { show(node, it, url) }
        }
        val films = content.select(".list-episodes .episode-box").mapNotNull { node ->
            val link = node.selectFirst(".episode-title a[href]") ?: return@mapNotNull null
            val page = postAddress(link.attr("href"), url) ?: return@mapNotNull null
            val group = node.selectFirst(".serie-name")?.text().orEmpty()
            if (!TextKey.fold(group).endsWith("filmler") || episodePath.containsMatchIn(page.toHttpUrl().encodedPath)) return@mapNotNull null
            val title = TextKey.clean(node.selectFirst(".episode-name")?.text().orEmpty())
            if (title.isBlank() || episodeNumber.containsMatchIn(title)) return@mapNotNull null
            Card(ContentRef(site.id, page, ContentKind.MOVIE), title, poster(node, url))
        }
        val heading = TextKey.fold(content.selectFirst("h1")?.text().orEmpty())
        val validList = content.selectFirst("#filterseries, .list-episodes, .list-series") != null || heading.startsWith("arama sonuclari")
        if (!validList) throw DataFailure(FailureKind.PARSE, "CanlıDizi liste yapısı tanınmadı", "catalog")
        val current = url.toHttpUrl()
        val currentPath = current.encodedPath.trimEnd('/').replace(Regex("/page/\\d+$"), "")
        val next = content.select("a.next[href], a[href]").firstNotNullOfOrNull { link ->
            if (!link.hasClass("next") && link.text().trim() != "»") return@firstNotNullOfOrNull null
            val nextUrl = site.catalogUrl(link.attr("href"), url)?.toHttpUrl() ?: return@firstNotNullOfOrNull null
            val nextPath = nextUrl.encodedPath.trimEnd('/')
            if (!Regex(Regex.escape(currentPath) + "/page/[1-9]\\d*").matches(nextPath) || nextPath == current.encodedPath.trimEnd('/')) return@firstNotNullOfOrNull null
            val sameQuery = if (current.query == null) nextUrl else nextUrl.newBuilder().encodedQuery(current.encodedQuery).build()
            PageCursor(site.id, sameQuery.toString(), index + 1)
        }
        return CatalogPage((shows + films).distinctBy { it.ref.id }, next)
    }

    private fun number(label: String): Pair<EpisodeNumber, Boolean>? {
        val m = episodeNumber.find(label) ?: return null
        val episode = m.groupValues[2].toIntOrNull()?.takeIf { it in 1..100000 } ?: return null
        val season = m.groupValues[1].toIntOrNull()
        if (season != null && season !in 1..1000) return null
        // A single display group for the provider's numbering when it publishes no season.
        return EpisodeNumber(season ?: 1, episode) to (season != null)
    }

    fun detail(body: String, url: String, seed: Card): Detail {
        val (doc, scope) = main(body, url)
        val heading = scope.selectFirst("h1")?.text().orEmpty()
        if (heading.isBlank()) throw DataFailure(FailureKind.PARSE, "CanlıDizi başlığı yok", "detail")
        val ref = seed.ref
        val canonical = doc.selectFirst("link[rel=canonical]")?.attr("href").orEmpty()
        if (ref.kind == ContentKind.SERIES) {
            if (seriesAddress(canonical, url) != ref.pageUrl) mismatch()
            val info = scope.selectFirst(".single-item") ?: mismatch()
            val title = TextKey.title(heading.replace(seasonHeading, ""))
            val genres = tags(metadata(info, "tur"))
            val explicitYear = year.find(metadata(info, "yapim yili"))?.value?.toIntOrNull()
            val card = seed.copy(title = title, poster = poster(info, url).ifBlank { seed.poster }, year = explicitYear ?: seed.year,
                imdb = score(metadata(info, "imdb")) ?: seed.imdb, genres = genres,
                imdbId = info.select("a[href]").firstNotNullOfOrNull { imdbId.matchEntire(it.attr("href"))?.groupValues?.get(1) }.orEmpty())
            val episodes = scope.select("#scrollbar-container .bolumust a[href]").mapNotNull { link ->
                val page = postAddress(link.attr("href"), url) ?: return@mapNotNull null
                if (!episodePath.containsMatchIn(page.toHttpUrl().encodedPath)) return@mapNotNull null
                val label = link.attr("title").ifBlank { link.selectFirst(".baslik")?.text().orEmpty() }
                val (n, _) = number(label) ?: return@mapNotNull null
                val name = TextKey.title(label)
                Episode(Card(ContentRef(site.id, page, ContentKind.EPISODE), name, card.poster, card.year,
                    episodeNumber = n, seriesRef = card.ref), card.ref, n)
            }.distinctBy { it.number }
            val description = info.selectFirst(".cat_ozet")?.clone()?.apply { selectFirst("strong")?.remove() }
                ?.text()?.trimStart(' ', ',').orEmpty()
            return Detail(card, description, genres, tags(metadata(info, "oyuncular")), episodes = episodes)
        }
        val declared = postAddress(canonical, url) ?: mismatch()
        val actual = postAddress(url, url) ?: mismatch()
        fun samePost(address: String): Boolean = address == ref.pageUrl || ref.kind == ContentKind.EPISODE &&
            CanliDiziPlayback.sameEpisodePost(address.toHttpUrl(), ref.pageUrl.toHttpUrl())
        if (ref.kind !in setOf(ContentKind.EPISODE, ContentKind.MOVIE) || !samePost(declared) || !samePost(actual)) mismatch()
        val base = ref.pageUrl.toHttpUrl()
        if (episodePath.containsMatchIn(base.encodedPath) != (ref.kind == ContentKind.EPISODE)) mismatch()
        val parent = scope.select(".infocontent a[rel~=category][href], a[rel~=category][href]").firstNotNullOfOrNull {
            seriesAddress(it.attr("href"), url)?.let { page -> ContentRef(site.id, page, ContentKind.SERIES) }
        }
        if (ref.kind == ContentKind.EPISODE && seed.seriesRef != null && parent != seed.seriesRef) mismatch()
        val observed = number(heading)?.first
        if (ref.kind == ContentKind.EPISODE && seed.episodeNumber != null && seed.episodeNumber != observed) mismatch()
        val card = seed.copy(title = TextKey.title(heading), poster = publicUrl(doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty(), url).orEmpty().ifBlank { seed.poster },
            seriesRef = parent.takeIf { ref.kind == ContentKind.EPISODE } ?: seed.seriesRef,
            episodeNumber = observed.takeIf { ref.kind == ContentKind.EPISODE },
            yearHint = titleYear.find(doc.title())?.groupValues?.get(1)?.toIntOrNull().takeIf { ref.kind == ContentKind.MOVIE } ?: seed.yearHint)
        val description = scope.selectFirst(".inepisode .entry-content, .inepisode .desc, .inepisode .description")?.text().orEmpty()
            .ifBlank { doc.selectFirst("meta[name=description]")?.attr("content").orEmpty() }
        // Preserve the library ID while binding alternates to the page actually served.
        return Detail(card, description, options = CanliDiziPlayback.options(site, scope, ref.copy(pageUrl = actual), url))
    }

    fun explicitEpisode(label: String): EpisodeNumber? = number(label)?.takeIf { it.second }?.first

    fun filters(body: String, url: String): FilterOptions {
        val (_, scope) = main(body, url)
        val values = scope.select("#filterseries input[name=tur][value]").map { it.attr("value").trim() }
            .filter(String::isNotBlank).distinct().map { FilterValue(it, it) }
        return FilterOptions(mapOf("genre" to values))
    }

    private fun mismatch(): Nothing = throw DataFailure(FailureKind.PARSE, "CanlıDizi içerik adresi yanıtla eşleşmiyor", "detail")
}
