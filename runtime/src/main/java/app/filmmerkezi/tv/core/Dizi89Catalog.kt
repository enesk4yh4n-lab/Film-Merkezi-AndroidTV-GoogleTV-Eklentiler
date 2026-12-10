package app.filmmerkezi.tv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** Public catalog parser for P023. It reads server-rendered HTML/JSON-LD only. */
internal object Dizi89Catalog {
    private val moviePath = Regex("^/film/([a-z0-9-]+)/?$")
    private val seriesPath = Regex("^/dizi/([a-z0-9-]+)/?$")
    private val seasonPath = Regex("^/dizi/([a-z0-9-]+)/sezon/([1-9]\\d{0,2})/?$")
    private val episodePath = Regex("^/dizi/([a-z0-9-]+)/sezon/([1-9]\\d{0,2})/bolum/([1-9]\\d{0,4})/?$")
    private val collectionPath = Regex("^/koleksiyon/([a-z0-9-]+)/?$")
    private val yearPattern = Regex("\\b(?:18[89]\\d|19\\d{2}|20\\d{2}|2100)\\b")

    private fun kind(@Suppress("UNUSED_PARAMETER") site: SiteSpec, url: String): ContentKind? {
        val path = url.toHttpUrl().encodedPath
        return when {
            moviePath.matches(path) -> ContentKind.MOVIE
            seriesPath.matches(path) -> ContentKind.SERIES
            episodePath.matches(path) -> ContentKind.EPISODE
            collectionPath.matches(path) -> ContentKind.COLLECTION
            else -> null
        }
    }

    fun list(site: SiteSpec, body: String, page: String): CatalogPage {
        HtmlData.verify(body)
        val doc = HtmlData.document(body, page)
        val cards = doc.select("main a[href]").mapNotNull { anchor ->
            val url = site.catalogUrl(anchor.attr("href"), page) ?: return@mapNotNull null
            val kind = kind(site, url) ?: return@mapNotNull null
            if (kind == ContentKind.EPISODE) return@mapNotNull null
            if (kind != ContentKind.COLLECTION && anchor.selectFirst("article.media-card") == null) return@mapNotNull null
            if (kind == ContentKind.COLLECTION && anchor.selectFirst("img") == null) return@mapNotNull null
            val title = HtmlData.text(anchor, "div.font-display, h2").ifBlank {
                anchor.selectFirst("img[alt]")?.attr("alt").orEmpty()
            }.let(TextKey::title)
            if (title.isBlank()) return@mapNotNull null
            val poster = CatalogPosters.image(anchor, page)
            val rating = anchor.select("span").firstNotNullOfOrNull { node ->
                if (node.text().contains("imdb", true) || node.attr("title").contains("imdb", true))
                    node.text().replace(',', '.').let { Regex("10(?:\\.0)?|[1-9](?:\\.\\d{1,2})?").find(it)?.value?.toDoubleOrNull() }
                else null
            }?.takeIf { it in 0.0..10.0 }
            val year = anchor.select("span").mapNotNull { yearPattern.find(it.text())?.value?.toIntOrNull() }
                .firstOrNull { it in 1888..2100 }
            Card(ContentRef(site.id, url, kind), title, poster, year, rating)
        }.distinctBy { it.ref.id }
        val currentUrl = page.toHttpUrl()
        val currentPath = currentUrl.encodedPath
        if (cards.isEmpty() && currentPath !in setOf("/ara", "/filmler", "/diziler", "/koleksiyonlar", "/trend") &&
            !doc.text().contains("sonuç bulunamadı", true) && !doc.text().contains("sonuç bulunamadi", true)) {
            throw DataFailure(FailureKind.PARSE, "Dizi89 katalog sayfası tanınmadı", "catalog")
        }
        val next = doc.select("a[href]").firstNotNullOfOrNull { anchor ->
            val target = site.catalogUrl(anchor.attr("href"), page)?.toHttpUrl() ?: return@firstNotNullOfOrNull null
            if (target.encodedPath != currentPath || target.queryParameterNames != currentUrl.queryParameterNames + "page") return@firstNotNullOfOrNull null
            if (currentUrl.queryParameterNames.filter { it != "page" }.any { target.queryParameterValues(it) != currentUrl.queryParameterValues(it) }) return@firstNotNullOfOrNull null
            if (target.queryParameterValues("page").size != 1) return@firstNotNullOfOrNull null
            val current = page.toHttpUrl().queryParameter("page")?.toIntOrNull() ?: 1
            val number = target.queryParameter("page")?.toIntOrNull() ?: return@firstNotNullOfOrNull null
            if (number != current + 1 || number !in 2..100000) return@firstNotNullOfOrNull null
            PageCursor(site.id, target.toString(), number)
        }
        return CatalogPage(cards.take(60), next)
    }

    fun detail(site: SiteSpec, body: String, seed: Card): Detail {
        HtmlData.verify(body)
        val page = site.catalogUrl(seed.ref.pageUrl) ?: invalid("Dizi89 içerik adresi geçersiz")
        val path = page.toHttpUrl().encodedPath
        val actualKind = kind(site, page) ?: invalid("Dizi89 içerik türü tanınmadı")
        val doc = HtmlData.document(body, page)
        val canonical = doc.selectFirst("link[rel=canonical]")?.attr("href")?.takeIf(String::isNotBlank)
            ?.let { site.catalogUrl(it, page) }
        if (canonical != null && canonical.trimEnd('/') != page.trimEnd('/')) invalid("Dizi89 sayfa kimliği eşleşmedi")

        if (actualKind == ContentKind.COLLECTION) return collectionDetail(site, doc, seed, page)

        val schemaType = when (actualKind) {
            ContentKind.MOVIE -> "Movie"
            ContentKind.SERIES -> "TVSeries"
            ContentKind.EPISODE -> "TVEpisode"
            else -> return invalid("Dizi89 içerik türü desteklenmiyor")
        }
        val schema = HtmlData.schemas(doc).firstOrNull {
            it.string("@type") == schemaType && site.catalogUrl(it.string("url"), page)?.trimEnd('/') == page.trimEnd()
        } ?: invalid("Dizi89 ana içerik metadata'sı bulunamadı")
        val title = TextKey.title(schema.string("name").ifBlank { HtmlData.text(doc, "main h1") })
        if (title.isBlank()) invalid("Dizi89 içerik başlığı boş")
        val genres = when (val value = schema.opt("genre")) {
            is JSONArray -> value.values().filterIsInstance<String>()
            is String -> listOf(value)
            else -> emptyList()
        }.map(TextKey::clean).filter(String::isNotBlank).distinct().take(30)
        val year = year(schema.string("datePublished"))
        val rating = schema.optJSONObject("aggregateRating")
        val imdb = rating?.takeIf { it.string("name").contains("imdb", true) || it.string("url").contains("imdb.com/") }
            ?.opt("ratingValue")?.toString()
            ?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it in 0.0..10.0 }
        val poster = publicUrl(schema.opt("image")?.let { if (it is JSONObject) it.optString("url") else it.toString() }.orEmpty(), page)
            .orEmpty().ifBlank { publicUrl(doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty(), page).orEmpty() }
        val parentUrl = if (actualKind == ContentKind.EPISODE) {
            site.catalogUrl(schema.optJSONObject("partOfSeries")?.string("url").orEmpty(), page)
                ?.takeIf { seriesPath.matches(it.toHttpUrl().encodedPath) }
                ?: return invalid("Dizi89 bölümünün ana dizisi doğrulanamadı")
        } else null
        val coordinates = if (actualKind == ContentKind.EPISODE) {
            val match = episodePath.matchEntire(path) ?: return invalid("Dizi89 bölüm numarası URL ile eşleşmedi")
            val season = match.groupValues[2].toIntOrNull() ?: return invalid("Dizi89 sezon numarası geçersiz")
            val declaredSeason = schema.optJSONObject("partOfSeason")?.optInt("seasonNumber")?.takeIf { it > 0 }
            if (declaredSeason != null && declaredSeason != season) invalid("Dizi89 sezon metadata'sı URL ile çelişiyor")
            if (parentUrl?.toHttpUrl()?.encodedPath?.trimEnd('/') != "/dizi/${match.groupValues[1]}") invalid("Dizi89 ana dizi bağlantısı URL ile çelişiyor")
            val number = schema.optInt("episodeNumber").takeIf { it > 0 } ?: match.groupValues[3].toIntOrNull()
                ?: return invalid("Dizi89 bölüm numarası eksik")
            val routeNumber = match.groupValues[3].toIntOrNull()
            if (routeNumber != number) return invalid("Dizi89 bölüm metadata'sı URL ile çelişiyor")
            EpisodeNumber(season, number)
        } else null
        val seriesRef = parentUrl?.let { ContentRef(site.id, it, ContentKind.SERIES) }
        val card = seed.copy(
            ref = seed.ref.copy(pageUrl = page, kind = actualKind), title = title, poster = poster.ifBlank { seed.poster },
            year = if (actualKind == ContentKind.EPISODE) null else year ?: seed.year, imdb = imdb ?: seed.imdb,
            originalTitle = schema.string("alternateName").ifBlank { seed.originalTitle },
            genres = genres, episodeNumber = coordinates,
            seriesRef = seriesRef,
            seriesIdentity = if (actualKind == ContentKind.EPISODE && seriesRef != null) {
                val parentTitle = schema.optJSONObject("partOfSeries")?.string("name").orEmpty()
                ContentIdentity.key(Card(seriesRef, parentTitle.ifBlank { parentRefSlug(seriesRef.pageUrl) }))
            } else seed.seriesIdentity,
            identityEvidence = IdentityEvidence(page, actualKind, year, originalTitle = schema.string("alternateName"),
                title = title, typeVerified = true, yearVerified = actualKind == ContentKind.EPISODE || year != null,
                detailChecked = true, season = coordinates?.season)
        )
        val description = schema.string("description").ifBlank { doc.selectFirst("meta[property=og:description]")?.attr("content").orEmpty() }
        val cast = schema.optJSONArray("actor")?.values()?.filterIsInstance<JSONObject>()?.mapNotNull {
            it.string("name").takeIf(String::isNotBlank)
        }?.take(60).orEmpty()
        val duration = schema.string("duration")
        val (episodes, seasons) = if (actualKind == ContentKind.SERIES) episodes(site, doc, card) else emptyList<Episode>() to emptyList()
        val sources = if (actualKind in setOf(ContentKind.MOVIE, ContentKind.EPISODE)) sources(site, doc, card.ref, page) else emptyList()
        return Detail(card, description, genres, cast, duration, episodes = episodes, options = sources, seasons = seasons)
    }

    private fun collectionDetail(site: SiteSpec, doc: Document, seed: Card, page: String): Detail {
        val title = TextKey.title(HtmlData.text(doc, "main h1").ifBlank {
            doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
        }.removeSuffix(" — Tüm Filmler"))
        val items = doc.select("main a[href]").mapNotNull { anchor ->
            if (anchor.selectFirst("article.media-card") == null) return@mapNotNull null
            val url = site.catalogUrl(anchor.attr("href"), page)?.toHttpUrl() ?: return@mapNotNull null
            if (!moviePath.matches(url.encodedPath)) return@mapNotNull null
            val name = HtmlData.text(anchor, "div.font-display").ifBlank { anchor.selectFirst("img[alt]")?.attr("alt").orEmpty() }
            if (name.isBlank()) return@mapNotNull null
            val releaseYear = anchor.select("span").mapNotNull { yearPattern.find(it.text())?.value?.toIntOrNull() }
                .firstOrNull { it in 1888..2100 } ?: 0
            CollectionEntry(itemsOrdinalPlaceholder(), TextKey.clean(name), releaseYear)
        }.mapIndexed { index, item -> item.copy(ordinal = index + 1) }
        return Detail(seed.copy(ref = seed.ref.copy(pageUrl = page, kind = ContentKind.COLLECTION), title = title),
            collectionItems = items)
    }

    private fun episodes(site: SiteSpec, doc: Document, parent: Card): Pair<List<Episode>, List<Int>> {
        val path = parent.ref.pageUrl.toHttpUrl().encodedPath
        val series = seriesPath.matchEntire(path) ?: return emptyList<Episode>() to emptyList()
        val slug = series.groupValues[1]
        val episodeNodes = doc.select("main a[href]").mapNotNull { anchor ->
            val url = site.catalogUrl(anchor.attr("href"), parent.ref.pageUrl) ?: return@mapNotNull null
            val match = episodePath.matchEntire(url.toHttpUrl().encodedPath) ?: return@mapNotNull null
            if (match.groupValues[1] != slug) return@mapNotNull null
            val season = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val number = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            val n = EpisodeNumber(season, number)
            val title = HtmlData.text(anchor, ".font-display").ifBlank { anchor.selectFirst("img[alt]")?.attr("alt").orEmpty() }
                .ifBlank { "${parent.title} · $season×$number" }
            val card = Card(ContentRef(site.id, url, ContentKind.EPISODE), TextKey.clean(title),
                CatalogPosters.image(anchor, parent.ref.pageUrl).ifBlank { parent.poster },
                seriesIdentity = ContentIdentity.key(parent), episodeNumber = n, seriesRef = parent.ref)
            Episode(card, parent.ref, n)
        }.distinctBy { it.number }.sortedWith(compareBy({ it.number.season }, { it.number.number }))
        val seasonsFromRoutes = doc.select("main a[href]").mapNotNull { anchor ->
            val url = site.catalogUrl(anchor.attr("href"), parent.ref.pageUrl) ?: return@mapNotNull null
            seasonPath.matchEntire(url.toHttpUrl().encodedPath)?.takeIf { it.groupValues[1] == slug }
                ?.groupValues?.get(2)?.toIntOrNull()
        }
        val declared = HtmlData.schemas(doc).firstOrNull { it.string("@type") == "TVSeries" }
            ?.optInt("numberOfSeasons")?.takeIf { it in 1..1000 }
        val seasons = (seasonsFromRoutes + episodeNodes.map { it.number.season } + listOfNotNull(declared)).distinct().sorted()
        return episodeNodes to seasons
    }

    fun sources(site: SiteSpec, doc: Document, content: ContentRef, page: String): List<SourceOption> {
        return doc.select("main iframe[src]").mapNotNull { frame ->
            val url = publicUrl(frame.attr("src"), page) ?: return@mapNotNull null
            val parsed = runCatching { url.toHttpUrl() }.getOrNull() ?: return@mapNotNull null
            url.takeIf { parsed.host == "dcdlc9f2bddfff97.xyz" &&
                parsed.encodedPath.matches(Regex("/player/[A-Za-z0-9_-]{8,80}/?")) &&
                parsed.encodedQuery == null && parsed.encodedFragment == null }
        }.distinct().map { player ->
            SourceOption("dizi89-ux-${TextKey.hash(player)}", content, "Dizi89 Player · HLS", player,
                extractor = "uxplayer-hls", fields = mapOf("playerUrl" to player))
        }
    }

    private fun year(value: String): Int? = yearPattern.find(value)?.value?.toIntOrNull()?.takeIf { it in 1888..2100 }
    private fun parentRefSlug(url: String) = url.toHttpUrl().encodedPath.trimEnd('/').substringAfterLast('/').replace('-', ' ')
    private fun invalid(message: String): Nothing = throw DataFailure(FailureKind.PARSE, message, "dizi89")
    private fun itemsOrdinalPlaceholder() = 0
}
