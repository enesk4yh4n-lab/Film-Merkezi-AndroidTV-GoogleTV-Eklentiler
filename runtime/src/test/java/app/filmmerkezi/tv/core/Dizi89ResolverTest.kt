package app.filmmerkezi.tv.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Dizi89ResolverTest {
    private val id="fixtureVideo123"
    private val player="https://dcdlc9f2bddfff97.xyz/player/$id"
    private val page="https://dizi89.life/dizi/example/sezon/1/bolum/1"
    private val option=SourceOption("fixture",ContentRef("dizi89",page,ContentKind.EPISODE),"Player",player,
        extractor="uxplayer-hls",fields=mapOf("playerUrl" to player))
    private fun setup()=Sites.remember(listOf(SiteSpec("dizi89","P023","https://dizi89.life","/ara?q=","/filmler","a","h2")))
    private fun config(host:String="cdn5.makesomthingup.click",path:String="/$id/master.m3u8?token=fixture")=
        "const playerConfig = { file: \"https://$host$path\", autostart:false };"
    private fun resolver(body:String,code:Int=200)=AddonSourceResolver(object:WebTransport {
        override suspend fun request(request:WebRequest):WebResponse {
            assertEquals(player,request.url);assertEquals(page,request.referer)
            return WebResponse(request.url,body,code)
        }
    },YoutubeResolver { _,_-> error("Unexpected YouTube request") })
    @Test fun actualResponseSelectsRotatedCdnAndPreservesHeaders()=runBlocking {
        setup();val result=resolver(config()).resolve(option)
        assertEquals("https://cdn5.makesomthingup.click/$id/master.m3u8?token=fixture",result.url)
        assertEquals(player,result.referer)
        assertEquals("https://dcdlc9f2bddfff97.xyz",result.headers["Origin"])
    }
    @Test fun rejectsWrongEpisodeAndLookalikeHost() {
        setup()
        for(body in listOf(config(path="/otherVideo/master.m3u8"),config(host="cdn5.makesomthingup.click.evil.example")))
            assertThrows(DataFailure::class.java){runBlocking{resolver(body).resolve(option)}}
    }
    @Test fun httpFailureDoesNotInventMedia() {
        setup();assertEquals(FailureKind.HTTP,assertThrows(DataFailure::class.java){runBlocking{resolver("Denied",403).resolve(option)}}.kind)
    }
    @Test fun unknownEnvelopeFailsClearly() {
        assertThrows(DataFailure::class.java){UxPlayerData.decode("<html>unexpected</html>")}
    }
    @Test fun capturedEncryptedPlayerResponseDecodesActualMedia()=runBlocking {
        val path=System.getenv("FM_P023_PLAYER_FIXTURE")
        org.junit.Assume.assumeTrue(path!=null)
        val decoded=UxPlayerData.decode(java.io.File(path!!).readText())
        assertTrue(decoded.contains("const playerConfig"))
        assertTrue(decoded.contains("https://one.makesomthingup.click/"))
        assertFalse(decoded.contains("master.m3u8?az"))
    }
    @Test fun searchPaginationPreservesQuery() {
        val site=SiteSpec("dizi89","P023","https://dizi89.life","/ara?q=","/filmler","a","h2")
        val result=Dizi89Catalog.list(site,"""<main></main><a href="/ara?q=other&page=2">wrong</a><a href="/ara?q=dragon&page=2">next</a>""","https://dizi89.life/ara?q=dragon")
        assertEquals("https://dizi89.life/ara?q=dragon&page=2",result.next?.url)
    }
    @Test fun starIconAloneDoesNotClaimImdb() {
        val site=SiteSpec("dizi89","P023","https://dizi89.life","/ara?q=","/filmler","a","h2")
        val result=Dizi89Catalog.list(site,"""<main><a href="/film/example"><article class="media-card"><div class="font-display">Example</div><span>star 8.5</span></article></a></main>""","https://dizi89.life/filmler")
        assertNull(result.cards.single().imdb)
    }
    @Test fun allMainPlayersArePreservedWithoutInventingMediaUrls() {
        val site=SiteSpec("dizi89","P023","https://dizi89.life","/ara?q=","/filmler","a","h2")
        val doc=HtmlData.document("""<main><iframe src="https://dcdlc9f2bddfff97.xyz/player/fixtureVideo1"></iframe><iframe src="https://dcdlc9f2bddfff97.xyz/player/fixtureVideo2"></iframe></main>""",page)
        val options=Dizi89Catalog.sources(site,doc,option.content,page)
        assertEquals(2,options.size)
        assertTrue(options.all{it.url==it.fields["playerUrl"]})
    }
    @Test fun mismatchedSeriesAndSeasonAreRejected() {
        val site=SiteSpec("dizi89","P023","https://dizi89.life","/ara?q=","/filmler","a","h2")
        for(pair in listOf("different" to 1,"example" to 2)) {
            val html="""<main><h1>Episode</h1></main><script type="application/ld+json">{"@type":"TVEpisode","name":"Episode","url":"$page","episodeNumber":1,"partOfSeries":{"url":"https://dizi89.life/dizi/${pair.first}"},"partOfSeason":{"seasonNumber":${pair.second}}}</script>"""
            assertThrows(DataFailure::class.java){Dizi89Catalog.detail(site,html,Card(option.content,"Episode"))}
        }
    }
    @Test fun encryptedEnvelopeResolvesOfflineWithoutLiveSiteOrScripts()=runBlocking {
        setup()
        val password="fixture-password-123";val salt="salt1234".toByteArray()
        var material=byteArrayOf();var previous=byteArrayOf()
        while(material.size<48){previous=java.security.MessageDigest.getInstance("MD5").digest(previous+password.toByteArray()+salt);material+=previous}
        val cipher=javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE,javax.crypto.spec.SecretKeySpec(material.copyOfRange(0,32),"AES"),javax.crypto.spec.IvParameterSpec(material.copyOfRange(32,48)))
        }
        val encrypted=java.util.Base64.getEncoder().encodeToString("Salted__".toByteArray()+salt+cipher.doFinal(config(path="/$id/master.m3u8?remove-me").toByteArray()))
        fun encode(s:String)=java.util.Base64.getEncoder().encodeToString(s.toByteArray()).reversed()
        val envelope="""var decode=function(s){return atob(s.split('').reverse().join(''))};
            var marker=["?remove","-me"].join(''); var ciphertext=decode("${encode(encrypted)}");
            var password=decode("${encode(password)}"); var replacement=decode(""); document.write(result);"""
        val result=resolver(envelope).resolve(option)
        assertEquals("https://cdn5.makesomthingup.click/$id/master.m3u8",result.url)
        assertEquals(player,result.referer)
    }
}
