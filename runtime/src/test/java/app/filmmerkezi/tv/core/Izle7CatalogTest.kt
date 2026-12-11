package app.filmmerkezi.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrl

class Izle7CatalogTest {
    @Test fun oldStoryUsesExplicitBreadcrumbAndShortDailymotionId() {
        val html=episodeHtml().replace("k5YQLhvlFoQCdwEkaWK","x7tkjfz")
            .replace("<div class=\"other-episodes\"><a href=\"$seriesUrl\" title=\"Arafta Tüm Bölümleri\">TÜMÜ</a></div>","<div class=\"breadcrumbs\"><a href=\"$seriesUrl\" title=\"Arafta\">Arafta</a></div>")
            .replace("Arafta - 1. Bölüm","Arafta - Hikâye")
        val detail=Izle7Catalog.detail(site,html,Card(ContentRef(site.id,episodeUrl,ContentKind.EPISODE),"Hikâye"))
        assertEquals(seriesUrl,detail.card.seriesRef?.pageUrl)
        assertEquals(null,detail.card.episodeNumber)
        assertEquals("x7tkjfz",detail.options.single().url.toHttpUrl().queryParameter("video"))
    }
    @Test fun unnumberedStoriesKeepTheirTitlesAndHaveNoInventedEpisodeNumber() {
        val site=SiteSpec("izle7","P024","https://www.izle7.com","/arama?q=","/kanal7/diziler","main a.category-item[href]",".category-item-title",seriesPath="/kanal7/diziler")
        val page="https://www.izle7.com/kanal7/kategori/kalp-gozu"
        val body="""<main><a class="category-item" href="/kanal7/izle-12345-kalp-gozu-kacis.html" title="Kalp Gözü - Kaçış">Kalp Gözü - Kaçış</a></main>"""
        val listing=Izle7Catalog.list(site,body,page)
        assertEquals("Kalp Gözü - Kaçış",listing.cards.single().title)
        assertEquals(ContentKind.EPISODE,listing.cards.single().ref.kind)
        assertEquals(null,listing.cards.single().episodeNumber)
        val detail=Izle7Catalog.detail(site,episodeHtml().replace("Arafta - 1. Bölüm","Arafta - Hikâye"),Card(ContentRef("izle7",episodeUrl,ContentKind.EPISODE),"Hikâye"))
        assertEquals(null,detail.card.episodeNumber)
        assertEquals(1,detail.options.size)
    }
    private val seriesUrl = "https://www.izle7.com/kanal7/kategori/arafta"
    private val episodeUrl = "https://www.izle7.com/kanal7/izle-79427-arafta-1-bolum-1-aralik-pazartesi.html"
    private val site = SiteSpec("izle7", "P024", "https://www.izle7.com", "/arama?q=", "/kanal7/diziler",
        "main a.category-item[href]", ".category-item-title", detailTitle = "main h1", seriesPath = "/kanal7/diziler",
        episodeSelector = ".episode-list-item[href]",
        contentPattern = Regex("^/kanal7/(?:diziler|kategori/[a-z0-9-]+|izle-[0-9]+-[a-z0-9-]+\\.html)$"))

    @Test fun seriesIndexContainsSeriesArchivesOnly() {
        val html = """<main><div class="category-content"><a class="category-item" href="/kanal7/kategori/arafta" title="Arafta"><figure><img data-original="https://izle7com.haber7.net/resize/500x281/a.jpg"></figure><div class="category-item-title">Arafta</div></a></div></main>"""
        val result = CatalogParser(site).list(html, "https://www.izle7.com/kanal7/diziler")
        assertEquals(listOf("Arafta"), result.cards.map { it.title })
        assertEquals(listOf(ContentKind.SERIES), result.cards.map { it.ref.kind })
    }

    @Test fun searchKeepsEpisodesInSeriesKindAndDropsTrailers() {
        val html = """<main><a class="category-item" href="$episodeUrl" title="Arafta 1. Bölüm - 1 Aralık Pazartesi">Arafta 1. Bölüm</a><a class="category-item" href="https://www.izle7.com/kanal7/izle-79463-arafta-4-bolum-fragmani-4-aralik-persembe.html" title="Arafta 4. Bölüm Fragmanı">Fragman</a></main>"""
        val result = CatalogParser(site).list(html, "https://www.izle7.com/arama?q=Arafta")
        assertTrue(result.cards.isEmpty()) // An episode title alone cannot invent its parent archive.
    }

    @Test fun seriesDetailReadsEpisodesAndNextPageWithoutTurningThemIntoMovies() {
        val html = """<main><div class="category-content"><a class="category-item" href="/kanal7/izle-82001-arafta-100-bolum-final-21-nisan-sali.html" title="Arafta 100. Bölüm (Final) - 21 Nisan Salı">Arafta 100. Bölüm</a><a class="category-item" href="/kanal7/izle-81967-arafta-99-bolum-20-nisan-pazartesi.html" title="Arafta 99. Bölüm - 20 Nisan Pazartesi">Arafta 99. Bölüm</a><a class="category-item" href="/kanal7/izle-81900-arafta-99-bolum-fragmani.html" title="Arafta 99. Bölüm Fragmanı">Fragman</a></div><div class="pagination"><a href="?page=1">1</a><a href="?page=2" rel="next">Sonraki</a></div></main>"""
        val seed = Card(ContentRef("izle7", seriesUrl, ContentKind.SERIES), "Arafta")
        val result = CatalogParser(site).detail(html, seed)
        assertEquals(ContentKind.SERIES, result.card.ref.kind)
        assertEquals(listOf(100, 99), result.episodes.map { it.number.number })
        assertEquals(listOf("https://www.izle7.com/kanal7/kategori/arafta?page=2"), result.episodePages)
    }

    @Test fun episodeDetailBindsParentAndEmitsOnlyValidatedDailymotionVideo() {
        Sites.updateMetadata(site)
        val html = episodeHtml()
        val seed = Card(ContentRef("izle7", episodeUrl, ContentKind.EPISODE), "Arafta 1. Bölüm")
        val result = CatalogParser(site).detail(html, seed)
        assertEquals("Arafta - 1. Bölüm", result.card.title)
        assertEquals(ContentKind.EPISODE, result.card.ref.kind)
        assertEquals(seriesUrl, result.card.seriesRef?.pageUrl)
        assertEquals(EpisodeNumber(1, 1), result.card.episodeNumber)
        assertEquals(null, result.card.sourceSeason)
        assertEquals(null, result.card.identityEvidence?.season)
        assertEquals("PT1H32M38S", result.duration)
        assertEquals(OptionState.UNSUPPORTED, result.options.single().state)
        assertEquals("geo.dailymotion.com", result.options.single().url.toHttpUrl().host)
        assertEquals("k5YQLhvlFoQCdwEkaWK", result.options.single().url.toHttpUrl().queryParameter("video"))
        assertEquals(episodeUrl, result.options.single().url.toHttpUrl().queryParameter("embedder"))
    }

    @Test fun episodeDetailReturnsOnlyOfficialDailymotionPlayerRoute() {
        Sites.updateMetadata(site)
        val option = CatalogParser(site).detail(episodeHtml(), Card(ContentRef("izle7", episodeUrl, ContentKind.EPISODE), "Arafta"))
            .options.single()
        assertEquals(OptionState.UNSUPPORTED, option.state)
        assertEquals("", option.extractor)
        assertEquals("geo.dailymotion.com", option.url.toHttpUrl().host)
        assertEquals("k5YQLhvlFoQCdwEkaWK", option.url.toHttpUrl().queryParameter("video"))
        assertEquals(episodeUrl, option.url.toHttpUrl().queryParameter("embedder"))
    }

    @Test fun mismatchedVideoIdAndEpisodeMetadataAreRejected() {
        Sites.updateMetadata(site)
        var failed = false
        val mismatch = episodeHtml().replace("crawler/video/k5YQLhvlFoQCdwEkaWK", "crawler/video/wrongId__123")
        failed = false
        try {
            CatalogParser(site).detail(mismatch, Card(ContentRef("izle7", episodeUrl, ContentKind.EPISODE), "Arafta"))
        } catch (_: DataFailure) { failed = true }
        assertTrue(failed)
    }

    private fun episodeHtml() = """<html><head><link rel="canonical" href="$episodeUrl"><script type="application/ld+json">{"@type":"NewsArticle","mainEntityOfPage":{"@id":"$episodeUrl"},"headline":"Arafta 1. Bölüm - 1 Aralık Pazartesi","articleSection":"Arafta","description":"Episode summary","image":{"url":"https://izle7com.haber7.net/resize/1200x700/a.jpg"}}</script><script type="application/ld+json">{"@type":"VideoObject","url":"$episodeUrl","duration":"PT1H32M38S","contentUrl":"https://www.dailymotion.com/crawler/video/k5YQLhvlFoQCdwEkaWK"}</script><script>var play_video = "k5YQLhvlFoQCdwEkaWK";</script></head><body><main><h1>Arafta - 1. Bölüm</h1><div class="other-episodes"><a href="$seriesUrl" title="Arafta Tüm Bölümleri">TÜMÜ</a></div></main></body></html>"""

}
