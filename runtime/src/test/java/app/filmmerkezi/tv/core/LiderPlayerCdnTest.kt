package app.filmmerkezi.tv.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.json.JSONObject

class LiderPlayerCdnTest {
    private val page = "https://liderfilmizle.vip/dizi/example/sezon-1/bolum-10"
    private val frame = "https://play.liderfilm.cc/embed/fixture"
    private val nested = "https://x.ag2m5.cfd/embed/fixture"
    private val endpoint = "https://x.ag2m5.cfd/dl?op=get_stream&view_id=13&hash=fixture"
    private val option = SourceOption("fixture", ContentRef("p018", page, ContentKind.EPISODE),
        "PlayerJS", frame, extractor = "lider-playerjs")

    private suspend fun resolve(media: String): ResolvedSource {
        Sites.remember(listOf(SiteSpec("p018", "P018", "https://liderfilmizle.vip", "/?search=", "/", "a", "h2")))
        return AddonSourceResolver(object : WebTransport {
            override suspend fun request(request: WebRequest): WebResponse {
                val body = when (request.url) {
                    frame -> """<iframe src="$nested"></iframe>"""
                    nested -> """<div id="test-player"></div><script>
                        new Playerjs({id:'test-player',file:''});
                        fetch('/dl?op=get_stream&view_id=13&hash=fixture');
                        </script>"""
                    endpoint -> JSONObject().put("url", media).toString()
                    else -> error("Unexpected request: ${request.url}")
                }
                return WebResponse(request.url, body, 200)
            }
        }, YoutubeResolver { _, _ -> error("Unexpected YouTube request") }).resolve(option)
    }

    @Test fun acceptsBothObservedCdnHosts() = runBlocking {
        for (host in listOf("qp21.uk-traffic-076.com", "o3zr.uk-traffic-076.com")) {
            val url = "https://$host/hls2/fixture/master.m3u8?t=fixture"
            val actual = resolve(url)
            assertEquals(url, actual.url)
            assertEquals("https://x.ag2m5.cfd/", actual.referer)
            assertEquals(StreamType.HLS, actual.type)
        }
    }

    @Test fun refusesLookalikeAndNonMediaPath() {
        for (url in listOf(
            "https://o3zr.uk-traffic-076.com.example.org/hls2/fixture/master.m3u8",
            "https://o3zr.uk-traffic-076.com/elsewhere/master.m3u8",
            "https://diziroom.com/clips/fixture.mp4",
        )) {
            assertEquals(FailureKind.UNSUPPORTED, assertThrows(DataFailure::class.java) {
                runBlocking { resolve(url) }
            }.kind)
        }
    }
}
