package app.filmmerkezi.tv.core

/** Evidence is scoped to one public content page. Derived facts never verify another page. */
data class IdentityEvidence(
    val pageUrl:String, val kind:ContentKind?=null, val year:Int?=null, val imdbId:String="",
    val originalTitle:String="", val aliases:List<String> = emptyList(), val title:String="",
    val typeVerified:Boolean=false,val yearVerified:Boolean=false,val detailChecked:Boolean=false,
    val imdbConflict:Boolean=false,val reason:String="",val referencePage:String="",val season:Int?=null,val revision:Int=4
)
object ContentIdentity {
    private val imdbPattern=Regex("^tt\\d{7,10}$")
    private val trailing=Regex("(?:\\s+|\\s*[-–—|:]\\s*)(?:full(?:\\s+hd)?(?:\\s+film)?|hd(?:\\s+film)?|1080p|720p|2160p|4k|izle|(?:turkce|ingilizce)\\s+(?:dublaj(?:li)?|altyazi(?:li)?)(?:\\s*(?:&|ve)\\s*(?:dublaj|altyazili))?|dublaj(?:li)?|altyazi(?:li)?|turkce)\\s*$")
    private val brands="netflix|disney(?:\\s+plus|\\+)?|hbo(?:\\s+max)?|max|amazon(?:\\s+prime)?|prime\\s+video|apple(?:\\s+tv\\+?)?|marvel|dc|hulu|paramount|peacock|mubi|blutv|exxen|gain|tabii"
    private val seasonPattern=Regex("(?:\\s+|\\s*[-–—|:]\\s*)(?:\\d+\\.?\\s*(?:sezon|season)(?:\\s*\\d+\\.?\\s*(?:bolum|episode))?|(?:sezon|season)\\s*\\d+)(?:\\s+(?:$brands))?\\s*$")
    private val countries="hint|yerli|turk|turkce|yabanci|kore|korece|japon|japonca|cin|cince|fransiz|fransizca|ispanyol|ispanyolca|alman|almanca|italyan|italyanca|ingiliz|ingilizce|amerikan|rus|rusca"
    private val category=Regex("(?:\\s+|\\s*[-–—|:]\\s*)(?:$brands|$countries)\\s+(?:film(?:i|leri|lerini)?|dizi(?:si|leri|lerini)?)\\s*$")
    private val edition=Regex("""(?i)\s*[\(\[]\s*(?:extended(?:\s+(?:version|versiyon))?|uzatilmis\s+versiyon|director'?s\s+cut|yonetmen\s+kurgusu|unrated|remastered)\s*[\)\]]\s*$""")
    private val platform=Regex("(?:\\s+|\\s*[-–—|:]\\s*)(?:disney\\s+plus|amazon\\s+prime|prime\\s+video|apple\\s+tv\\+?)\\s*$")
    fun cleanTitle(value:String,year:Int?=null):String {
        var s=TextKey.clean(org.jsoup.parser.Parser.unescapeEntities(value,false).replace('\u00a0',' ')).take(300)
        repeat(12){
            val before=s
            // Match folded text while retaining the original displayed spelling.
            val folded=s.replace('İ','i').lowercase(java.util.Locale.ROOT).replace('ı','i').replace('ş','s').replace('ğ','g').replace('ü','u').replace('ö','o').replace('ç','c')
            val match=trailing.find(folded)?:seasonPattern.find(folded)?:category.find(folded)?:platform.find(folded)?:edition.find(folded)
            if(match!=null&&match.range.first>0)s=s.take(match.range.first).trim()
            if(year!=null)s=s.replace(Regex("(?:\\s*[-–—:(]\\s*|\\s+)$year\\s*\\)?$"),"").trim()
            if(s==before)return s
        }
        return s.ifBlank{value}
    }
    fun key(c:Card):String {
        if(c.workId.isNotBlank())return c.workId
        if(c.ref.kind==ContentKind.EPISODE)return if(c.seriesIdentity.isNotBlank()&&c.episodeNumber!=null)"EPISODE:${c.seriesIdentity}:s${c.episodeNumber.season}:e${c.episodeNumber.number}"else c.ref.id
        if(c.ref.kind==ContentKind.COLLECTION)return c.ref.id
        val evidence = c.identityEvidence?.takeIf { it.pageUrl.substringBefore('#') == c.ref.pageUrl.substringBefore('#') }
        val kind = evidence?.kind ?: c.ref.kind
        val imdb = if (evidence?.imdbConflict == true) "" else evidence?.imdbId?.ifBlank { c.imdbId } ?: c.imdbId
        if (imdbPattern.matches(imdb)) return "$kind:$imdb"
        val year = evidence?.year ?: c.year ?: return c.ref.id
        val title = TextKey.fold(cleanTitle(c.originalTitle.ifBlank { c.title }, year))
        return "$kind:${year}:$title"
    }
}
