package app.filmmerkezi.tv.core

interface SiteProvider {
    val site: SiteSpec
    suspend fun search(query:String,next:PageCursor?=null):CatalogPage
    suspend fun browse(kind:ContentKind=ContentKind.MOVIE,next:PageCursor?=null):CatalogPage
    suspend fun detail(card:Card):Detail
    suspend fun episodes(card:Card):List<Episode>
}

