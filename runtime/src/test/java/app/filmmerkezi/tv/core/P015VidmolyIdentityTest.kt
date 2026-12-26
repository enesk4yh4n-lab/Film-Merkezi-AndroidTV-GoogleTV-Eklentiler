package app.filmmerkezi.tv.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class P015VidmolyIdentityTest {
    private val page = "https://www.filmifullizle.news/film/example"
    private val wrapper = "https://www.filmifullizle.news/smplayer/embed2.php?vid=https://vidmoly.me/embed-f4ypnoq091d8.html"
    private val encodedWrapper = "https://www.filmifullizle.news/smplayer/embed2.php?vid=https%3A%2F%2Fvidmoly.me%2Fembed-f4ypnoq091d8.html"
    private val frame = "https://vidmoly.biz/embed-bbu4kl5w61of.html"
    private val originalId = "f4ypnoq091d8"
    private val aliasId = "bbu4kl5w61of"
    private val media = "https://prx-1350-ant-d.vmpx.online/hls2/01/03109/${originalId}_n/master.m3u8?fixture=1"
    private val option = SourceOption("p015-source1", ContentRef("p015", page), "Vidmoly", wrapper)

    private fun player(fileCode: String, mediaId: String) = """
        <div id="vplayer"></div><script>
        var file_code = '$fileCode';
        var player = jwplayer("vplayer");
        player.setup({sources:[{file:"https://prx-1350-ant-d.vmpx.online/hls2/01/03109/${mediaId}_n/master.m3u8?fixture=1"}]});
        </script>
    """.trimIndent()

    private fun resolve(body: String, sourceUrl: String = wrapper): ResolvedSource {
        Sites.remember(listOf(SiteSpec("p015", "P015", "https://www.filmifullizle.news", "/?s=", "/", "a", "h2")))
        val sourceOption = option.copy(url = sourceUrl)
        return runBlocking {
            AddonSourceResolver(object : WebTransport {
                override suspend fun request(request: WebRequest): WebResponse {
                    val content = when (request.url) {
                        sourceUrl -> """<iframe src="$frame"></iframe>"""
                        frame -> body
                        else -> error("Unexpected request: ${request.url}")
                    }
                    return WebResponse(request.url, content, 200)
                }
            }, YoutubeResolver { _, _ -> error("Unexpected YouTube request") }).resolve(sourceOption)
        }
    }

    @Test fun refreshedEmbedAliasKeepsOriginalMediaIdentity() {
        val actual = resolve(player(aliasId, originalId))
        assertEquals(media, actual.url)
    }

    @Test fun encodedWrapperQueryKeepsTheOriginalIdentity() {
        assertEquals(media, resolve(player(aliasId, originalId), encodedWrapper).url)
    }

    @Test fun refreshedAliasRejectsUnrelatedOrMislabeledMedia() {
        for (body in listOf(player(aliasId, "another12345"), player("another12345", originalId))) {
            val failure = assertThrows(DataFailure::class.java) { resolve(body) }
            assertEquals("identity", failure.stage)
        }
    }
}
