package app.filmmerkezi.tv.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HdfdSearchTest {
    private class FixtureTransport : WebTransport {
        val requests=mutableListOf<WebRequest>()
        override suspend fun request(request:WebRequest):WebResponse {
            requests+=request
            return when {
                request.url.endsWith("/api/arama/jeton")->WebResponse(request.url,"""{"j":"fixtureToken123","s":${System.currentTimeMillis()/1000+600},"sure":1800}""")
                request.url.contains("/api/search?")-> {
                    assertEquals("fixtureToken123",request.headers["x-hdfd-j"])
                    assertTrue(request.headers["x-hdfd-s"]!!.toLong()>System.currentTimeMillis()/1000)
                    WebResponse(request.url,"""{"results":[{"baslik":"Matrix","slug":"matrix","orijinalBaslik":"The Matrix","yayinYili":1999}],"series":[{"baslik":"Vision Quest","slug":"vision-quest","yayinYili":2026}],"totalPages":1}""")
                }
                else->error("Unexpected URL: ${request.url}")
            }
        }
    }

    private fun provider(transport:FixtureTransport)=AddonSiteProvider(
        SiteSpec("hdfilmdelisi","P009","https://hdfilmdelisi1.com","/api/search?q=","/","a.poster","h2",seriesPath="/api/series/new?page=1"),
        transport,Dispatchers.Default)

    @Test fun searchGetsShortLivedTokenAndParsesMoviesAndSeries()=runBlocking {
        val transport=FixtureTransport()
        val result=provider(transport).search("matrix",null)
        assertEquals(listOf("/api/arama/jeton","/api/search?q=matrix"),transport.requests.map{it.url.removePrefix("https://hdfilmdelisi1.com")})
        assertEquals(listOf("Matrix","Vision Quest"),result.cards.map{it.title})
        assertEquals(listOf(ContentKind.MOVIE,ContentKind.SERIES),result.cards.map{it.ref.kind})
    }

    @Test fun searchesReuseTokenInMemoryOnly()=runBlocking {
        val transport=FixtureTransport();val provider=provider(transport)
        provider.search("matrix",null);provider.search("vision",null)
        assertEquals(1,transport.requests.count{it.url.endsWith("/api/arama/jeton")})
        assertEquals(2,transport.requests.count{it.url.contains("/api/search?")})
    }
}
