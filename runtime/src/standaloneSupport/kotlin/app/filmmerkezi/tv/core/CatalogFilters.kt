package app.filmmerkezi.tv.core

enum class CatalogOrder { DEFAULT, YEAR, RATING, TITLE }
enum class CatalogOrigin { LOCAL, FOREIGN }
data class CatalogQuery(val kind:ContentKind=ContentKind.MOVIE,val genre:String="",val year:Int?=null,val language:String="",val minRating:Double=0.0,val order:CatalogOrder=CatalogOrder.DEFAULT,val origin:CatalogOrigin?=null){
    val filtered get()=genre.isNotBlank()||year!=null||language.isNotBlank()||minRating>0||origin!=null
    val signature get()=TextKey.hash(listOf(kind,genre,year,language,minRating,order,origin?.name.orEmpty()).joinToString("|"))
    fun accepts(c:Card,remote:Set<String> = emptySet())= (year==null||c.year==year||c.year==null&&"year" in remote)&&(minRating<=0||(c.imdb?:-1.0)>=minRating||c.imdb==null&&"rating" in remote)&&
        (language.isBlank()||TextKey.fold(c.language).contains(language)||c.language.isBlank()&&"language" in remote)&&(genre.isBlank()||c.genres.any{GenreKey.key(it)==GenreKey.key(genre)}||c.genres.isEmpty()&&"genre" in remote)&&
        (origin==null||CatalogOriginPolicy.matches(c,origin))
}
object GenreKey {
    fun key(s:String):String {val n=TextKey.fold(s.replace(Regex("\\s*\\(\\d+\\)\\s*$"),"")).removeSuffix(" izle").removeSuffix(" filmleri").removeSuffix(" filmi").removeSuffix(" filmler").removeSuffix(" dizileri").removeSuffix(" diziler");return when(n){"action"->"aksiyon";"drama"->"dram";"comedy"->"komedi";"horror"->"korku";"thriller"->"gerilim";"romance","romantic"->"romantik";"science fiction","sci fi","bilimkurgu"->"bilim kurgu";"adventure"->"macera";"fantasy"->"fantastik";"animation"->"animasyon";"family"->"aile";"documentary"->"belgesel";"mystery"->"gizem";"crime"->"suc";"war"->"savas";else->n}}
}
object CatalogOriginPolicy {
    private val localLabels=setOf("yerli","yerli film","yerli dizi","turk filmi","turk dizisi")
    private val foreignLabels=setOf("yabanci","yabanci film","yabanci dizi")
    private fun labels(c:Card)=buildList{addAll(c.genres);addAll(c.catalogCategories);addAll(c.identityCategories)}.map{TextKey.fold(it)}.filter{it.isNotBlank()}
    private fun countries(c:Card)=c.productionCountries.map{TextKey.fold(it)}.filter{it.isNotBlank()}
    fun origin(c:Card):CatalogOrigin? {
        val cs=countries(c)
        if(cs.any{it=="tr"||it=="tur"||it=="turkiye"||it=="turkey"}) return CatalogOrigin.LOCAL
        if(cs.isNotEmpty()) return CatalogOrigin.FOREIGN
        val ls=labels(c)
        if(ls.any{it in localLabels}) return CatalogOrigin.LOCAL
        if(ls.any{it in foreignLabels}) return CatalogOrigin.FOREIGN
        val lang=TextKey.fold(c.language)
        if(lang.contains("turk")||lang.contains("dublaj")||lang.contains("altyazi")) return CatalogOrigin.LOCAL
        return null
    }
    fun matches(c:Card,wanted:CatalogOrigin):Boolean = origin(c)==wanted
}
data class FilterValue(val value:String,val label:String)
data class FilterOptions(val values:Map<String,List<FilterValue>> = emptyMap())
data class FilterCoverage(val siteId:String,val remote:Set<String>,val local:Set<String>,val checked:Int=0,val omitted:Int=0){val partial get()=local.isNotEmpty()}
