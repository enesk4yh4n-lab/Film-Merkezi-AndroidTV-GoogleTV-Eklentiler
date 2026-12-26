package app.filmmerkezi.tv.core

import okhttp3.HttpUrl.Companion.toHttpUrl

data class SiteSpec(
    val id: String, val name: String, val base: String, val search: String, val list: String,
    val cards: String, val title: String, val detailTitle: String = "h1", val description: String = "[itemprop=description], .movie-description",
    val poster: String = "img", val year: String = ".year", val imdb: String = ".imdb",
    val language: String = ".language", val seriesPath: String? = null,
    val contentPattern: Regex = Regex("^/[a-z0-9-]+/(?:[1-9]\\d*/)?$"),
    val episodeSelector: String = "a[href*=\"-sezon-\"][href*=\"-bolum\"], a[href*=\"/bolum/\"], a.season-episode",
    val genres: String = "[itemprop=genre], a[rel~=category], a[href*=\"/tur/\"], a[href*=\"/kategori/\"]",
    val catalogAliases:Set<String> = emptySet()
) {
    fun catalogUrl(value: String, page: String = "$base/"): String? {
        if(value.isBlank()||value.trim().startsWith("#"))return null
        val url = page.toHttpUrl().resolve(value.trim()) ?: return null
        val origin = base.toHttpUrl()
        return url.takeIf { it.scheme == origin.scheme && (it.host == origin.host||it.host in catalogAliases) && it.port == origin.port && it.username.isEmpty() && it.password.isEmpty() }
            ?.newBuilder()?.host(origin.host)?.fragment(null)?.build()?.toString()
    }
    fun canonical(value: String): String = if (id in setOf("filmcibaba", "lovefilmizle", "fixfullfilmizle")) value.replace(Regex("/[1-9]\\d*/$"), "/") else value
    fun kind(url: String): ContentKind = when {
        Regex("/(?:bolum/|bolumler/|izle/\\d+/|sezon-\\d+/bolum-)|-\\d+-sezon-\\d+-bolum").containsMatchIn(url) -> ContentKind.EPISODE
        Regex("/(?:dizi/|diziler/|tv-dizisi/)|-\\d+-sezon-").containsMatchIn(url) || id == "dizibox" -> ContentKind.SERIES
        else -> ContentKind.MOVIE
    }
    fun supports(kind:ContentKind)=when(kind){
        ContentKind.SERIES,ContentKind.EPISODE->seriesPath!=null
        ContentKind.MOVIE->seriesPath==null||list!=seriesPath
        ContentKind.COLLECTION->true
    }
}

