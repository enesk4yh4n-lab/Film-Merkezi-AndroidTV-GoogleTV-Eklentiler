package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Document

internal class DizipalizmCatalog(private val site: SiteSpec) {
    companion object {
        private val rootContent = Regex("/(film|dizi|anime|koleksiyon)/[A-Za-z0-9-]+/?")
        private val episodePath = Regex("/dizi/([A-Za-z0-9-]+)/sezon-(\\d{1,4})/bolum-(\\d{1,6})/?")
        private val animeEpisode = Regex("/anime/([A-Za-z0-9-]+)-drakkar-series-\\d+-s(\\d{1,4})-b(\\d{1,6})/?")
        private val genreSlug = Regex("[a-z][a-z0-9-]{0,60}")
        private val pagePath = Regex("/(?:filmler|diziler|animeler)(?:/[A-Za-z0-9-]+)*/?")
        private val yearText = Regex("\\b(?:18[89]\\d|19\\d{2}|20\\d{2}|2100)\\b")
        private fun year(value: String) = yearText.find(value)?.value?.toIntOrNull()?.takeIf { it in 1888..2100 }
        fun directType(url: String): StreamType? = when (url.toHttpUrl().encodedPath.substringAfterLast('.').lowercase()) {
            "m3u8" -> StreamType.HLS
            "mp4" -> StreamType.MP4
            "webm" -> StreamType.WEBM
            "mpd" -> StreamType.DASH
            else -> null
        }
    }

    private fun content(raw: String, page: String, collapseEpisode: Boolean = false): ContentRef? {
        val address = site.catalogUrl(raw, page) ?: return null
        val url = address.toHttpUrl()
        if (url.query != null) return null
        val path = url.encodedPath.trimEnd('/')
        val episode = episodePath.matchEntire(path) ?: animeEpisode.matchEntire(path)
        if (episode != null) {
            if (!collapseEpisode) return ContentRef(site.id, address, ContentKind.EPISODE)
            val parent = if (path.startsWith("/anime/")) "/anime/" else "/dizi/"
            return ContentRef(site.id, site.base + parent + episode.groupValues[1], ContentKind.SERIES)
        }
        val kind = when (rootContent.matchEntire(path)?.groupValues?.get(1)) {
            "film" -> ContentKind.MOVIE
            "dizi", "anime" -> ContentKind.SERIES
            "koleksiyon" -> ContentKind.COLLECTION
            else -> return null
        }
        return ContentRef(site.id, address, kind)
    }

    fun list(body: String, page: String, section: Boolean = false, route: String? = null): CatalogPage {
        val doc = HtmlData.document(body, page)
        val path = page.toHttpUrl().encodedPath
        val cards = doc.select("main .content-card a.card-link[href]").mapNotNull { link ->
            val ref = content(link.attr("href"), page, collapseEpisode = true) ?: return@mapNotNull null
            val title = HtmlData.text(link, ".card-title").ifBlank { return@mapNotNull null }
            val category = when {
                ref.pageUrl.toHttpUrl().encodedPath.startsWith("/anime/") -> listOf("Anime")
                path.startsWith("/filmler/animasyon") -> listOf("Animasyon")
                else -> emptyList()
            }
            Card(ref, title, HtmlData.image(link, page), year(HtmlData.text(link, ".card-year")),
                rating(HtmlData.text(link, ".card-rating")), genres = category)
        }.distinctBy { it.ref.id }.take(80)
        if (cards.isEmpty() && doc.selectFirst("main .no-results, main .empty-state") == null) {
            throw DataFailure(FailureKind.PARSE, "Dizipal katalog biçimi tanınamadı", "catalog")
        }
        val next = doc.selectFirst(".pagination a[rel=next][href]")?.attr("href")
            ?.let { site.catalogUrl(it, page) }?.let { url ->
                val target = url.toHttpUrl()
                val prefix = route ?: path.trimEnd('/').replace(Regex("/page/[1-9]\\d*$"), "")
                val number = target.encodedPath.removePrefix("$prefix/").toIntOrNull()
                    ?.takeIf { it in 2..100000 && target.query == null } ?: return@let null
                val address = if (section) site.base + "$prefix/page/$number" else url
                PageCursor(site.id, address, number)
            }
        return CatalogPage(cards, next)
    }

    fun detail(body: String, seed: Card): Detail {
        val page = seed.ref.pageUrl
        val doc = HtmlData.document(body, page)
        val kind = seed.ref.kind
        val required = when (kind) {
            ContentKind.MOVIE -> "Movie"
            ContentKind.SERIES -> "TVSeries"
            ContentKind.EPISODE -> "TVEpisode"
            ContentKind.COLLECTION -> "CollectionPage"
        }
        val schema = HtmlData.schemas(doc).firstOrNull {
            it.optString("@type") == required && site.catalogUrl(it.optString("url"), page)?.trimEnd('/') == page.trimEnd('/')
        } ?: throw DataFailure(FailureKind.PARSE, "Dizipal ana içerik bilgisi bulunamadı", "detail")
        val title = HtmlData.text(doc, "main h1").ifBlank { schema.optString("name") }
        val description = schema.optString("description")
        if (kind == ContentKind.COLLECTION) {
            val items = doc.select("main a.content-card__link[href]").distinctBy { it.attr("href") }.mapIndexedNotNull { i, link ->
                val name = HtmlData.text(link)
                if (name.isBlank() || content(link.attr("href"), page) == null) null
                else CollectionEntry(i + 1, name, year(link.closest("article")?.text().orEmpty().replace(name, "")) ?: 0)
            }
            return Detail(seed.copy(title = title), description, collectionItems = items)
        }
        val number = if (kind == ContentKind.EPISODE) number(schema.optInt("seasonNumber"), schema.optInt("episodeNumber")) else null
        val parent = schema.optJSONObject("partOfSeries")?.optString("url")?.let { content(it, page) }
            ?.takeIf { it.kind == ContentKind.SERIES }
        val released = if (kind == ContentKind.EPISODE) seed.year else year(schema.optString("datePublished"))
        val original = schema.optString("alternateName").ifBlank { HtmlData.text(doc, "main .watch-title-top .original-title") }
        val imdbId = doc.select("main .series-hero a[href*=imdb.com/title/], main .watch-title-top a[href*=imdb.com/title/]").mapNotNull { a ->
            val url = publicUrl(a.attr("href"), page)?.toHttpUrl() ?: return@mapNotNull null
            if (url.host !in setOf("imdb.com", "www.imdb.com")) null else Regex("^/title/(tt\\d{7,10})/?$")
                .matchEntire(url.encodedPath)?.groupValues?.get(1)
        }.distinct().singleOrNull().orEmpty()
        val genres = (strings(schema, "genre") + seed.genres).distinct()
        val poster = seed.poster.ifBlank {
            val images = strings(schema, "image")
            publicUrl(images.lastOrNull().orEmpty(), page).orEmpty()
        }
        val card = seed.copy(title = title, poster = poster, year = released ?: seed.year,
            imdb = rating(schema.optJSONObject("aggregateRating")?.optString("ratingValue").orEmpty()) ?: seed.imdb,
            originalTitle = original, imdbId = imdbId, genres = genres, episodeNumber = number ?: seed.episodeNumber,
            seriesRef = parent ?: seed.seriesRef, identityEvidence = IdentityEvidence(page, kind, released, imdbId,
                original, title = title, typeVerified = true, yearVerified = released != null && kind != ContentKind.EPISODE, detailChecked = true))
        val cast = schema.optJSONArray("actor")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }.take(60)
        }.orEmpty()
        return Detail(card, description, genres, cast, schema.optString("duration"),
            episodes = if (kind == ContentKind.SERIES) episodes(doc, card) else emptyList(),
            options = if (kind in setOf(ContentKind.MOVIE, ContentKind.EPISODE)) sources(doc, seed.ref) else emptyList())
    }

    private fun episodes(doc: Document, parent: Card): List<Episode> =
        doc.select("main [data-pal-season-panel] a.detail-episode-item[href]").mapNotNull { link ->
            val ref = content(link.attr("href"), parent.ref.pageUrl)?.takeIf { it.kind == ContentKind.EPISODE } ?: return@mapNotNull null
            val collapsed = content(ref.pageUrl, parent.ref.pageUrl, collapseEpisode = true)
            if (collapsed?.id != parent.ref.id) return@mapNotNull null
            val path = ref.pageUrl.toHttpUrl().encodedPath
            val match = episodePath.matchEntire(path) ?: animeEpisode.matchEntire(path) ?: return@mapNotNull null
            val n = number(match.groupValues[2].toInt(), match.groupValues[3].toInt()) ?: return@mapNotNull null
            if (link.closest("[data-pal-season-panel]")?.attr("data-pal-season-panel")?.toIntOrNull() != n.season) return@mapNotNull null
            val title = HtmlData.text(link, ".detail-episode-title").ifBlank { "${parent.title} · ${n.season}×${n.number}" }
            val episode = Card(ref, title, HtmlData.image(link, ref.pageUrl).ifBlank { parent.poster }, parent.year,
                seriesIdentity = ContentIdentity.key(parent), seriesRef = parent.ref, episodeNumber = n)
            Episode(episode, parent.ref, n)
        }.distinctBy { it.number }.sortedWith(compareBy({ it.number.season }, { it.number.number }))

    fun collections(body: String): List<Card> {
        val address = site.base + "/koleksiyonlar"
        val doc = HtmlData.document(body, address)
        return doc.select("main a[href^=/koleksiyon/][aria-label]").mapNotNull { link ->
            val ref = content(link.attr("href"), address) ?: return@mapNotNull null
            val title = link.attr("aria-label").removeSuffix(" koleksiyonunu aç").trim()
            if (title.isBlank()) null else Card(ref, title, HtmlData.image(link, address))
        }.distinctBy { it.ref.id }
    }


    fun sources(doc: Document, ref: ContentRef): List<SourceOption> =
        doc.select("main [data-pal-player][data-source], main [data-pal-source], main .watch-page video[src], main .watch-page video source[src]").mapNotNull { node ->
            val raw = node.attr("data-pal-source").ifBlank { node.attr("data-source") }.ifBlank { node.attr("src") }
            val url = publicUrl(raw, ref.pageUrl)?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            val host = url.toHttpUrl().host
            val direct = directType(url) != null
            val label = if (host == "japierdolevid.com") "Drakkar" else host
            SourceOption(ref.id + ":" + TextKey.hash(url), ref, HtmlData.text(node).takeIf { node.hasAttr("data-pal-source") && it.isNotBlank() } ?: label, url,
                state = if (direct) OptionState.AVAILABLE else OptionState.UNSUPPORTED,
                reason = if (direct) "" else "Bu kaynak tarayıcı oynatıcısı gerektiriyor")
        }.distinctBy { it.url }

    fun filters(films: String, series: String): FilterOptions {
        val genres = listOf(films, series).flatMap { body -> genreOptions(HtmlData.document(body, site.base)) }
            .distinctBy { GenreKey.key(it.label) }
        return FilterOptions(mapOf("genre" to genres))
    }

    fun browse(query: CatalogQuery, cursor: PageCursor?, unverifiedCandidates: Boolean, fetch: (String) -> WebResponse): CatalogPage {
        val root = when (query.kind) {
            ContentKind.MOVIE -> "/filmler"
            ContentKind.SERIES -> "/diziler"
            else -> return CatalogPage(emptyList())
        }
        val remote = mutableSetOf<String>()
        val local = mutableSetOf<String>()
        val filters = mutableListOf<String>()
        if (query.genre.isNotBlank()) {
            val available = genreOptions(HtmlData.document(fetch(site.base + root).body, site.base))
            val option = available.firstOrNull { it.value == query.genre || GenreKey.key(it.label) == GenreKey.key(query.genre) }
            if (option == null) return CatalogPage(emptyList(), coverage = FilterCoverage(site.id, emptySet(), setOf("genre")))
            filters += option.value
            remote += "genre"
        }
        query.year?.takeIf { it in 1888..2100 }?.let { filters += it.toString(); remote += "year" }
        if (query.minRating > 0) local += "rating"
        if (query.language.isNotBlank()) local += "language"
        when (query.order) {
            CatalogOrder.YEAR -> { filters += "siralama-year-top"; remote += "sort" }
            CatalogOrder.RATING -> { filters += "siralama-imdb-top"; remote += "sort" }
            CatalogOrder.TITLE -> local += "sort"
            else -> Unit
        }
        val entry = root + filters.joinToString("") { "/$it" }
        val page = cursor?.page ?: 1
        val path = if (page == 1) entry else "$entry/$page"
        val url = site.base + path
        if (page !in 1..100000 || !pagePath.matches(path) ||
            cursor != null && (cursor.siteId != site.id || cursor.fields["query"] != query.signature || cursor.url != url)) {
            throw DataFailure(FailureKind.PARSE, "Dizipal devam adresi değişti", "pagination")
        }
        val response = fetch(url)
        val parsed = list(response.body, response.url, route = entry)
        val visible = parsed.cards.filter { it.ref.kind == query.kind &&
            (unverifiedCandidates || query.accepts(it, remote)) }
        val sorted = if (query.order == CatalogOrder.TITLE) visible.sortedBy { TextKey.fold(it.title) } else visible
        return parsed.copy(cards = sorted, next = parsed.next?.copy(fields = mapOf("query" to query.signature)),
            coverage = FilterCoverage(site.id, remote, local, omitted = parsed.cards.size - visible.size))
    }

    private fun genreOptions(doc: Document): List<FilterValue> =
        doc.select("main select[data-pal-filter][aria-label=Kategori] option[value]").mapNotNull { node ->
            val slug = node.attr("value").substringAfterLast('/')
            if (!genreSlug.matches(slug) || slug in setOf("filmler", "diziler", "animeler")) null else FilterValue(slug, node.text())
        }

    private fun rating(raw: String) = raw.replace(',', '.').trim().toDoubleOrNull()?.takeIf { it in 0.0..10.0 }
    private fun number(season: Int, episode: Int) =
        if (season in 0..1000 && episode in 1..100000) EpisodeNumber(season, episode) else null
    private fun strings(value: JSONObject, key: String): List<String> {
        val array = value.optJSONArray(key)
        return if (array == null) listOfNotNull((value.opt(key) as? String)?.takeIf(String::isNotBlank))
            else (0 until array.length()).mapNotNull { (array.opt(it) as? String)?.takeIf(String::isNotBlank) }
    }
}
