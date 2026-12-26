package app.filmmerkezi.tv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** P013's current public API. Old FilmIzleBabam paths are never guessed into new records. */
internal class DiziFilmNow(private val site:SiteSpec,private val network:WebTransport) {
    companion object {
        fun accepts(site:SiteSpec)=site.id=="filmizlebabam"&&site.base.toHttpUrl().host=="dizifilmnow.com"
        private val detailPath=Regex("^/(film|dizi|seriler)/([a-z0-9-]+)(?:/sezon-([1-9]\\d{0,2})/bolum-([1-9]\\d{0,4}))?/?$")
    }
    private fun fail(message:String):Nothing=throw DataFailure(FailureKind.PARSE,message,"p013")
    private fun address(raw:String)=site.catalogUrl(raw)?:fail("P013 site dışı adres")
    private suspend fun get(path:String):String=network.request(WebRequest(address(path),site.base+"/",byteLimit=2*1024*1024)).body
    private suspend fun json(path:String)=JSONObject(get(path))
    private fun rows(value:JSONArray?)=value?.values()?.filterIsInstance<JSONObject>().orEmpty()
    private fun texts(value:JSONArray?)=value?.values()?.filterIsInstance<String>()?.map(TextKey::clean)?.filter(String::isNotBlank).orEmpty()
    private fun image(raw:String)=if(raw.isBlank())"" else site.catalogUrl(raw).orEmpty()
    private fun year(data:JSONObject)=data.optInt("year").takeIf{it in 1888..2100}
    private fun imdb(data:JSONObject):String {
        val details=data.optJSONObject("data")
        return listOf(data.optString("imdb_id"),details?.optString("imdb_id").orEmpty(),details?.optJSONObject("external_ids")?.optString("imdb_id").orEmpty())
            .firstOrNull{it.matches(Regex("tt\\d{7,10}"))}.orEmpty()
    }
    private fun card(data:JSONObject):Card? {
        val kind=when(data.optString("kind")){"movie"->ContentKind.MOVIE;"tv","series"->ContentKind.SERIES;"franchise"->ContentKind.COLLECTION;else->return null}
        val slug=data.optString("slug").takeIf{it.matches(Regex("[a-z0-9-]+"))}?:return null
        if(data.optLong("id")<=0)return null
        val title=TextKey.clean(data.optString("title")).takeIf(String::isNotBlank)?:return null
        val page=site.base+when(kind){ContentKind.SERIES->"/dizi/";ContentKind.COLLECTION->"/seriler/";else->"/film/"}+slug
        val details=data.optJSONObject("data")?:JSONObject()
        val genres=texts(details.optJSONArray("genres"))
        return AdultContent.genres(Card(ContentRef(site.id,page,kind),title,image(data.optString("poster")),year(data),
            originalTitle=TextKey.clean(data.optString("original_title")),imdbId=imdb(data),
            genres=genres,productionCountries=texts(details.optJSONArray("countries")),
            adultEvidence=if(data.optBoolean("adult")||details.optBoolean("adult"))AdultEvidence(page,"site:adult")else null,
            identityEvidence=IdentityEvidence(page,kind,year(data),imdb(data),data.optString("original_title"),title=title,
                typeVerified=true,yearVerified=year(data)!=null,detailChecked=false)),genres)
        // The public rating is not labelled IMDb; it must not become Card.imdb.
    }
    private fun primary(body:String,test:(JSONObject)->Boolean)=findJson(HtmlData.flight(body),test)?:fail("P013 sayfa verisi okunamadı")
    private fun listing(body:String,page:String):CatalogPage {
        val data=if(body.trimStart().startsWith("{"))JSONObject(body)else primary(body){it.optJSONArray("items")!=null&&it.has("page")&&it.has("total")}
        val items=data.optJSONArray("items")?:fail("P013 katalog verisi eksik")
        val current=page.toHttpUrl()
        val number=data.optInt("page",1)
        val next=if(body.trimStart().startsWith("{"))null else HtmlData.document(body,page).select("a[href]").firstNotNullOfOrNull { link ->
            val target=site.catalogUrl(link.attr("href"),page)?.toHttpUrl()?:return@firstNotNullOfOrNull null
            if(target.encodedPath!=current.encodedPath||target.queryParameter("page")?.toIntOrNull()!=number+1)return@firstNotNullOfOrNull null
            if(current.queryParameterNames.filter{it!="page"}.any{current.queryParameterValues(it)!=target.queryParameterValues(it)})return@firstNotNullOfOrNull null
            PageCursor(site.id,target.toString(),number+1)
        }
        return CatalogPage(rows(items).mapNotNull(::card),next)
    }
    suspend fun call(operation:String,input:JSONObject):JSONObject = when(operation) {
        "describe"->JSONObject().put("sdk",3)
        "search"->{
            require(input.isNull("next")||!input.has("next")){"P013 search pagination unsupported"}
            val q=TextKey.clean(input.getString("query"));require(q.length in 1..100)
            val url=site.base.toHttpUrl().newBuilder().encodedPath("/api/public/search").addQueryParameter("q",q).build().toString()
            PluginWire.page(listing(get(url),url))
        }
        "browse","filtered"->{
            val query=input.optJSONObject("query")?.let(PluginWire::query)
            val kind=query?.kind?:ContentKind.valueOf(input.getString("kind"))
            val path=if(kind==ContentKind.SERIES)"/diziler" else "/filmler"
            val target=input.optJSONObject("next")?.let(PluginWire::cursor)?.let{
                require(it.siteId==site.id&&address(it.url).toHttpUrl().encodedPath==path);address(it.url)
            }?: (site.base+path).toHttpUrl().newBuilder().apply {
                if(query?.genre?.isNotBlank()==true) {
                    val genre=options().values["genre"].orEmpty().firstOrNull{GenreKey.key(it.label)==GenreKey.key(query.genre)}
                    genre?.let{addQueryParameter("genre",it.value)}
                }
            }.build().toString()
            val page=listing(get(target),target)
            PluginWire.page(if(query==null)page else page.copy(cards=page.cards.filter{query.accepts(it)}))
        }
        "parseList"->PluginWire.page(listing(input.getString("body"),address(input.getString("url"))))
        "detail"->PluginWire.detail(detail(Contracts.readCard(input.getJSONObject("card"))))
        "episodes"->JSONObject().put("episodes",JSONArray(detail(Contracts.readCard(input.getJSONObject("card"))).episodes.map(PluginWire::episode)))
        "collections"->JSONObject().put("cards",JSONArray(listing(get("/seriler"),site.base+"/seriler").cards.filter{it.ref.kind==ContentKind.COLLECTION}.map(Contracts::card)))
        "options"->PluginWire.options(options())
        "resolve"->{
            val source=resolve(PluginWire.option(input.getJSONObject("option")))
            val id=source.url.toHttpUrl().encodedPath.substringAfter("/session/").substringBefore('/')
            Contracts.source(source).put("navigation",JSONObject().put("pluginSession",JSONObject().put("siteId",site.id).put("id",id)))
        }
        "sessionStatus","sessionClose"->{
            val id=input.getString("sessionId");require(id.matches(Regex("[a-f0-9]{16,128}")))
            val close=operation=="sessionClose"
            network.request(WebRequest(site.base+"/api/public/playback/"+(if(close)"close/"else"status/")+id,
                site.base+"/",if(close)"POST"else"GET",body=if(close)""else null,
                headers=mapOf("Origin" to site.base,"Content-Type" to "application/json"),timeoutMs=5000,byteLimit=256*1024))
            JSONObject()
        }
        "trim"->JSONObject()
        else->throw DataFailure(FailureKind.UNSUPPORTED,"P013 işlem desteklenmiyor","plugin")
    }
    private suspend fun options():FilterOptions {
        val doc=HtmlData.document(get("/filmler"),site.base+"/filmler")
        return FilterOptions(mapOf("genre" to doc.select("select[name=genre] option[value]")
            .filter{it.attr("value").isNotBlank()}.map{FilterValue(it.attr("value"),it.text())}))
    }
    private suspend fun detail(seed:Card):Detail {
        val page=address(seed.ref.pageUrl)
        val path=detailPath.matchEntire(page.toHttpUrl().encodedPath)?:fail("P013 kayıt eski siteye ait; yeni katalogdan seçin")
        val family=path.groupValues[1];val slug=path.groupValues[2]
        if(family=="seriler") {
            val data=primary(get(page)){it.optString("kind")=="franchise"&&it.optString("slug")==slug&&it.optJSONArray("items")!=null}
            val selected=card(data)?:fail("P013 koleksiyon eksik")
            return Detail(selected,description=data.optString("overview"),collectionItems=rows(data.optJSONArray("items")).mapNotNull(::card)
                .mapIndexed{index,c->CollectionEntry(index+1,c.title,c.year?:0,c.aliases)})
        }
        val data=json("/api/public/content/$slug")
        val parent=card(data)?:fail("P013 içerik bulunamadı")
        if(parent.ref.pageUrl!=site.base+"/$family/$slug")fail("P013 içerik kimliği eşleşmedi")
        val contentId=data.getLong("id").toString()
        if(path.groupValues[3].isNotBlank()) {
            require(parent.ref.kind==ContentKind.SERIES)
            val season=path.groupValues[3].toInt();val episode=path.groupValues[4].toInt()
            val item=json("/api/public/series/$slug/seasons/$season/episodes/$episode")
            if(item.optLong("content_id").toString()!=contentId||item.optInt("season_number")!=season||item.optInt("episode_number")!=episode)fail("P013 bölüm kimliği eşleşmedi")
            val c=episode(parent,item)
            return description(c,item,contentId,item.getLong("id").toString())
        }
        val result=description(parent,data,contentId)
        if(parent.ref.kind!=ContentKind.SERIES)return result
        val first=json("/api/public/series/$slug/episodes?season=1&page=1")
        val seasons=rows(first.optJSONArray("seasons")).mapNotNull{it.optInt("number").takeIf{n->n in 0..1000}}.distinct().sorted()
        val episodes=mutableListOf<Episode>()
        for(season in seasons) {
            var part=if(season==1)first else json("/api/public/series/$slug/episodes?season=$season&page=1")
            var count=1
            while(true) {
                if(part.optJSONObject("series")?.optLong("id")?.toString()!=contentId||part.optInt("season")!=season)fail("P013 sezon kimliği eşleşmedi")
                for(item in rows(part.optJSONArray("items"))) {
                    if(item.optLong("content_id").toString()!=contentId||item.optInt("season_number")!=season)fail("P013 bölüm başka diziye ait")
                    val c=episode(parent,item)
                    episodes.add(Episode(c,parent.ref,requireNotNull(c.episodeNumber),item.optString("overview")))
                }
                if(!part.optBoolean("hasMore"))break
                if(++count>100||episodes.size>10000)throw DataFailure(FailureKind.LIMIT,"P013 bölüm sınırı","episodes")
                part=json("/api/public/series/$slug/episodes?season=$season&page=$count")
            }
        }
        return result.copy(options=emptyList(),episodes=episodes.distinctBy{it.number}.sortedWith(compareBy({it.number.season},{it.number.number})),seasons=seasons)
    }
    private fun episode(parent:Card,item:JSONObject):Card {
        val season=item.optInt("season_number",-1);val number=item.optInt("episode_number")
        if(season !in 0..1000||number !in 1..100000||item.optLong("id")<=0)fail("P013 bölüm numarası eksik")
        return Card(ContentRef(site.id,parent.ref.pageUrl+"/sezon-$season/bolum-$number",ContentKind.EPISODE),
            parent.title+" · $season. Sezon $number. Bölüm",image(item.optString("image")).ifBlank{parent.poster},
            originalTitle=item.optString("original_title"),imdbId=imdb(item),episodeNumber=EpisodeNumber(season,number),seriesRef=parent.ref)
    }
    private fun description(card:Card,data:JSONObject,contentId:String,episodeId:String=""):Detail {
        val meta=data.optJSONObject("data")?:JSONObject()
        val unavailable=data.optBoolean("teaser_only")||data.optBoolean("upcoming")
        val option=SourceOption("p013:$contentId:$episodeId",card.ref,"P013",card.ref.pageUrl,"dfn-api",
            if(unavailable)OptionState.UNSUPPORTED else OptionState.AVAILABLE,if(unavailable)"Henüz yayınlanmadı"else"",
            mapOf("contentId" to contentId,"episodeId" to episodeId))
        return Detail(card.copy(identityEvidence=card.identityEvidence?.copy(detailChecked=true)),data.optString("overview"),card.genres,
            rows(meta.optJSONArray("cast")).map{it.optString("name")}.filter(String::isNotBlank),
            meta.optInt("runtime").takeIf{it>0}?.let{"$it dk"}.orEmpty(),options=listOf(option))
    }
    private suspend fun resolve(option:SourceOption):ResolvedSource {
        require(option.content.siteId==site.id&&detailPath.matches(address(option.content.pageUrl).toHttpUrl().encodedPath))
        val id=option.fields["contentId"]?.toLongOrNull()?.takeIf{it>0}?:fail("P013 oynatma kimliği eksik")
        val body=JSONObject().put("contentId",id).put("retry",false)
        option.fields["episodeId"]?.takeIf(String::isNotBlank)?.let{body.put("episodeId",it.toLongOrNull()?.takeIf{n->n>0}?:fail("P013 bölüm kimliği eksik"))}
        val response=network.request(WebRequest(site.base+"/api/public/playback/start",option.content.pageUrl,"POST",body=body.toString(),
            headers=mapOf("Content-Type" to "application/json","Origin" to site.base),timeoutMs=20000,byteLimit=256*1024))
        val data=JSONObject(response.body);val session=data.optString("id")
        if(data.optString("state")!="ready"||!session.matches(Regex("[a-f0-9]{16,128}")))
            throw DataFailure(FailureKind.UNSUPPORTED,"P013 yayın hazır değil","resolve")
        val media=address(data.optString("src"))
        if(!media.toHttpUrl().encodedPath.startsWith("/api/public/playback/session/$session/")||!media.toHttpUrl().encodedPath.endsWith(".m3u8"))fail("P013 yayın adresi eşleşmedi")
        return ResolvedSource(option.id,option.label,media,StreamType.HLS,referer=option.content.pageUrl,
            userAgent=app.filmmerkezi.tv.SiteHttpPolicy.forProvider(site.id),headers=mapOf("Origin" to site.base))
    }
}
