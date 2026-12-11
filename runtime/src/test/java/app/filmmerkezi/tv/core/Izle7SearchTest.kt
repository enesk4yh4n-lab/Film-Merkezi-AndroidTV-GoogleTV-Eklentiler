package app.filmmerkezi.tv.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Izle7SearchTest {
    private val site=SiteSpec("izle7","P024","https://www.izle7.com","/arama?q=","/kanal7/diziler","main a.category-item[href]",".category-item-title",seriesPath="/kanal7/diziler")
    @Test fun searchReturnsVerifiedArchivesAndReusesIndexAcrossQueriesAndBrowse()=runBlocking {
        val requests=mutableListOf<String>()
        val transport=object:WebTransport {
            override suspend fun request(request:WebRequest):WebResponse {
                requests+=request.url
                return WebResponse(request.url,"""<main><a class="category-item" href="/kanal7/kategori/arafta" title="Arafta">Arafta</a><a class="category-item" href="/kanal7/kategori/ruzgarli-tepe" title="Rüzgarlı Tepe">Rüzgarlı Tepe</a></main>""")
            }
        }
        val provider=AddonSiteProvider(site,transport,Dispatchers.Default)
        assertEquals(listOf("Arafta"),provider.search("arafta",null).cards.map{it.title})
        assertEquals(listOf("Rüzgarlı Tepe"),provider.search("ruzgarli",null).cards.map{it.title})
        assertEquals(2,provider.browse(ContentKind.SERIES,null).cards.size)
        assertEquals(1,requests.size)
        assertTrue(provider.search("not-present",null).cards.isEmpty())
        provider.trim();provider.search("arafta",null)
        assertEquals(2,requests.size)
    }
}
