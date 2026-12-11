package app.filmmerkezi.tv.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document

/** İzle7's public Kanal 7 series catalog and official Dailymotion embed metadata. */
internal object Izle7Catalog {
    private val seriesPath = Regex("^/kanal7/kategori/[a-z0-9-]+/?$")
    private val episodePath = Regex("^/kanal7/izle-[0-9]+-[a-z0-9-]+\\.html$")
    private val numberInTitle = Regex("\\b([1-9]\\d{0,4})\\s*\\.\\s*Bölüm\\b", RegexOption.IGNORE_CASE)
    private val videoId = Regex("^[A-Za-z0-9_-]{6,80}$")

    private fun path(site: SiteSpec, value: String): String? =
        site.catalogUrl(value)?.toHttpUrlOrNull()?.encodedPath

    fun list(site: SiteSpec, body: String, page: String): CatalogPage {
        HtmlData.verify(body)
        val doc = HtmlData.document(body, page)
        val pagePath = page.toHttpUrl().encodedPath
        val cards = when {
            pagePath == "/kanal7/diziler" -> seriesCards(site, doc, page)
            pagePath == "/arama" -> seriesCards(site, doc, page)
            seriesPath.matches(pagePath) -> episodeCards(site, doc, page, null)
            else -> emptyList()
        }
        if (cards.isEmpty() && pagePath !in setOf("/arama", "/kanal7/diziler") && !seriesPath.matches(pagePath) &&
            !doc.text().contains("sonuç bulunamadı", true)) {
            throw DataFailure(FailureKind.PARSE, "İzle7 katalog sayfası tanınmadı", "catalog")
        }
        val next = pageLinks(site, doc, page).firstOrNull()
        return CatalogPage(cards.take(60), next?.let { PageCursor(site.id, it, pageNumber(it)) })
    }

    fun detail(site: SiteSpec, body: String, seed: Card): Detail {
        HtmlData.verify(body)
        val page = site.catalogUrl(seed.ref.pageUrl) ?: invalid("İzle7 içerik adresi geçersiz")
        val pagePath = page.toHttpUrl().encodedPath
        val doc = HtmlData.document(body, page)
        val canonical = doc.selectFirst("link[rel=canonical]")?.attr("href")?.takeIf(String::isNotBlank)
            ?.let { site.catalogUrl(it, page) }
        if (canonical != null && canonical.trimEnd('/') != page.trimEnd('/')) invalid("İzle7 sayfa kimliği eşleşmedi")

        if (seriesPath.matches(pagePath)) return seriesDetail(site, doc, seed, page)
        if (!episodePath.matches(pagePath)) invalid("İzle7 içerik türü tanınmadı")

        val schemas = HtmlData.schemas(doc)
        val article = schemas.firstOrNull { schema ->
            schema.string("@type") == "NewsArticle" &&
                site.catalogUrl(schema.optJSONObject("mainEntityOfPage")?.string("@id").orEmpty(), page)
                    ?.trimEnd('/') == page.trimEnd('/')
        } ?: invalid("İzle7 bölüm metadata'sı bulunamadı")
        val video = schemas.firstOrNull { schema ->
            schema.string("@type") == "VideoObject" &&
                site.catalogUrl(schema.string("url"), page)?.trimEnd('/') == page.trimEnd('/')
        } ?: invalid("İzle7 video metadata'sı bulunamadı")

        val title = TextKey.title(HtmlData.text(doc, "main h1").ifBlank { article.string("headline") })
        if (title.isBlank()) invalid("İzle7 bölüm başlığı boş")
        val episode = episodeNumber(title)
        val seriesName = TextKey.title(article.string("articleSection"))
        if (seriesName.isBlank()) invalid("İzle7 ana dizi adı bulunamadı")
        val parent = parentSeries(site, doc, page, seriesName)
        val sourceOptions = sources(site, doc, seed.ref, page)
        if (sourceOptions.isEmpty()) invalid("İzle7 resmi Dailymotion kaynağı bulunamadı")

        val image = schemaImage(article, page)
            .ifBlank { publicUrl(doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty(), page).orEmpty() }
        val card = seed.copy(
            ref = seed.ref.copy(pageUrl = page, kind = ContentKind.EPISODE),
            title = title,
            poster = image.ifBlank { seed.poster },
            year = null,
            seriesRef = parent,
            seriesIdentity = ContentIdentity.key(Card(parent, seriesName)),
            episodeNumber = episode,
            identityEvidence = IdentityEvidence(page, ContentKind.EPISODE, title = title, typeVerified = true,
                detailChecked = true, season = null)
        )
        return Detail(card, article.string("description").ifBlank { video.string("transcript") },
            duration = video.string("duration"), options = sourceOptions.map { it.copy(content = card.ref) })
    }

    fun sources(site: SiteSpec, doc: Document, content: ContentRef, page: String): List<SourceOption> {
        val video = HtmlData.schemas(doc).firstOrNull { schema ->
            schema.string("@type") == "VideoObject" && site.catalogUrl(schema.string("url"), page)?.trimEnd('/') == page.trimEnd('/')
        } ?: return emptyList()
        val id = crawlerId(video.string("contentUrl")) ?: return emptyList()
        val body = doc.outerHtml()
        val playerId = Regex("\\bvar\\s+play_video\\s*=\\s*['\"]([A-Za-z0-9_-]{6,80})['\"]")
            .find(body)?.groupValues?.get(1) ?: return emptyList()
        if (playerId != id || !videoId.matches(id)) return emptyList()
        val player = HttpUrl.Builder().scheme("https").host("geo.dailymotion.com")
            .addPathSegments("player/x7tmt.html").addQueryParameter("video", id)
            .addQueryParameter("embedder", page).build().toString()
        return listOf(SourceOption("izle7-dm-${TextKey.hash(page + id)}", content, "Dailymotion",
            player, state = OptionState.UNSUPPORTED,
            reason = "Resmi Dailymotion oynatıcı oturumu gerekiyor"))
    }

    fun episodes(site: SiteSpec, doc: Document, parent: Card): List<Episode> =
        episodeCards(site, doc, parent.ref.pageUrl, parent)
            .mapNotNull { card ->
                val number = card.episodeNumber ?: return@mapNotNull null
                Episode(card, parent.ref, number)
            }

    fun episodePages(site: SiteSpec, doc: Document, parent: Card, page: String): List<String> =
        pageLinks(site, doc, page).filter { seriesPath.matches(it.toHttpUrl().encodedPath) && sameSeries(site, parent.ref.pageUrl, it) }

    private fun seriesCards(site: SiteSpec, doc: Document, page: String): List<Card> = doc.select("main a.category-item[href]")
        .mapNotNull { anchor ->
            val url = site.catalogUrl(anchor.attr("href"), page) ?: return@mapNotNull null
            if (!seriesPath.matches(url.toHttpUrl().encodedPath)) return@mapNotNull null
            val title = TextKey.title(anchor.attr("title").ifBlank { HtmlData.text(anchor, ".category-item-title") }.ifBlank { HtmlData.text(anchor) })
            if (title.isBlank()) return@mapNotNull null
            Card(ContentRef(site.id, site.canonical(url), ContentKind.SERIES), title, CatalogPosters.image(anchor, page))
        }.distinctBy { it.ref.id }

    private fun seriesDetail(site: SiteSpec, doc: Document, seed: Card, page: String): Detail {
        val title = TextKey.title(doc.title().substringBefore(" Kategorisindeki Videolar").substringBefore(" - izle7"))
            .ifBlank { TextKey.title(seed.title) }
        if (title.isBlank()) invalid("İzle7 dizi başlığı boş")
        val card = seed.copy(ref = seed.ref.copy(pageUrl = page, kind = ContentKind.SERIES), title = title,
            poster = seed.poster.ifBlank { doc.selectFirst("main a.category-item img")?.let { CatalogPosters.image(it, page) }.orEmpty() })
        val episodes = episodes(site, doc, card)
        val pages = if(episodes.isNotEmpty())episodePages(site, doc, card, page)else emptyList()
        return Detail(card, episodes = episodes, episodePages = pages, seasons = episodes.map { it.number.season }.distinct().sorted())
    }

    private fun episodeCards(site: SiteSpec, doc: Document, page: String, parent: Card?): List<Card> =
        doc.select("main a.category-item[href], main a.episode-list-item[href]").mapNotNull { anchor ->
            val url = site.catalogUrl(anchor.attr("href"), page) ?: return@mapNotNull null
            if (!episodePath.matches(url.toHttpUrl().encodedPath)) return@mapNotNull null
            val title = TextKey.title(anchor.attr("title").ifBlank { HtmlData.text(anchor, ".category-item-title") }.ifBlank { HtmlData.text(anchor) })
            if(title.isBlank()||title.contains("fragman",true))return@mapNotNull null
            val number = episodeNumber(title)
            val seriesRef = parent?.ref
            Card(ContentRef(site.id, url, ContentKind.EPISODE), title, CatalogPosters.image(anchor, page)
                .ifBlank { parent?.poster.orEmpty() }, seriesIdentity = parent?.let { ContentIdentity.key(it) }.orEmpty(),
                episodeNumber = number, seriesRef = seriesRef)
        }.distinctBy { it.ref.id }.sortedByDescending { it.episodeNumber?.number ?: 0 }

    private fun parentSeries(site: SiteSpec, doc: Document, page: String, seriesName: String): ContentRef {
        val anchor = doc.select(".other-episodes a[href*='/kanal7/kategori/']")
            .firstOrNull { it.attr("title").contains("Tüm Bölümleri", true) || it.text().trim().equals("TÜMÜ", true) }
            ?: doc.select(".breadcrumbs a[href*='/kanal7/kategori/']").firstOrNull {
                TextKey.fold(it.attr("title").ifBlank{it.text()})==TextKey.fold(seriesName)
            } ?: invalid("İzle7 bölümünün ana dizi bağlantısı bulunamadı")
        val address = site.catalogUrl(anchor.attr("href"), page) ?: invalid("İzle7 ana dizi adresi geçersiz")
        if (!seriesPath.matches(address.toHttpUrl().encodedPath)) invalid("İzle7 ana dizi rotası geçersiz")
        val parentTitle = TextKey.title(anchor.attr("title").replace(Regex("\\s*Tüm Bölümleri\\s*$", RegexOption.IGNORE_CASE), ""))
        if (parentTitle.isNotBlank() && TextKey.fold(parentTitle) != TextKey.fold(seriesName))
            invalid("İzle7 bölüm ana dizisi metadata ile çelişiyor")
        return ContentRef(site.id, site.canonical(address), ContentKind.SERIES)
    }

    private fun pageLinks(site: SiteSpec, doc: Document, page: String): List<String> {
        val current = site.catalogUrl(page)?.toHttpUrl() ?: return emptyList()
        val currentPage = current.queryParameter("page")?.toIntOrNull() ?: 1
        return doc.select(".pagination a[href], a[rel=next]").mapNotNull { anchor ->
            val address = site.catalogUrl(anchor.attr("href"), page)?.toHttpUrl() ?: return@mapNotNull null
            if (address.encodedPath != current.encodedPath || !sameSeries(site, page, address.toString())) return@mapNotNull null
            val n = address.queryParameter("page")?.toIntOrNull() ?: return@mapNotNull null
            address.toString().takeIf { n == currentPage + 1 && n in 2..100000 }
        }.distinct().take(1)
    }

    private fun sameSeries(site: SiteSpec, a: String, b: String): Boolean =
        site.catalogUrl(a)?.toHttpUrl()?.encodedPath == site.catalogUrl(b)?.toHttpUrl()?.encodedPath

    private fun pageNumber(address: String): Int = address.toHttpUrl().queryParameter("page")?.toIntOrNull() ?: 2
    private fun episodeNumber(title: String): EpisodeNumber? {
        if (title.contains("fragman", true)) return null
        val number = numberInTitle.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        // İzle7 publishes these as continuous shows without a season field.
        return EpisodeNumber(1, number)
    }

    private fun crawlerId(address: String): String? {
        val url = address.toHttpUrlOrNull() ?: return null
        if (url.scheme != "https" || url.host != "www.dailymotion.com" || url.port != 443 || url.query != null || url.fragment != null) return null
        return Regex("^/crawler/video/([A-Za-z0-9_-]{6,80})/?$").matchEntire(url.encodedPath)?.groupValues?.get(1)
    }

    private fun schemaImage(schema: JSONObject, page: String): String {
        val image = schema.opt("image")
        val raw = when (image) {
            is String -> image
            is JSONObject -> image.string("url")
            else -> ""
        }
        return publicUrl(raw, page).orEmpty()
    }

    private fun invalid(message: String): Nothing = throw DataFailure(FailureKind.PARSE, message, "izle7")
}
