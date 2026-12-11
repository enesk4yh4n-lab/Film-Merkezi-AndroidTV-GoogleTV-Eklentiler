package app.filmmerkezi.tv.core

internal class NewPipeYoutube(@Suppress("UNUSED_PARAMETER") network: WebTransport) : YoutubeResolver {
    override suspend fun resolve(option: SourceOption, url: String): ResolvedSource =
        throw DataFailure(FailureKind.UNSUPPORTED, "YouTube çözümleyici bileşeni gerekli", "youtube")
}
