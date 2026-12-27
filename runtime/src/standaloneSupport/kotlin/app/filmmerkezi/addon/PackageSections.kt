package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.*
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginHost
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/** Category requests and pagination belong to the installed package, not the APK. */
internal object PackageSections {
    private data class Route(val path:String,val kinds:Set<ContentKind>,val parameter:String)
    fun read(input:JSONObject,entry:Plugin,host:PluginHost):JSONObject {
        val metadata=input.getJSONObject("site")
        val site=PluginWire.site(metadata)
        val section=input.getString("section")
        require(section in setOf("ANIMATION","DRAMA_SHORT"))
        val declared=metadata.getJSONObject("catalogSections").getJSONArray(section)
        require(declared.length() in 1..4)
        val routes=List(declared.length()){i->
            val value=declared.getJSONObject(i)
            val kinds=value.optJSONArray("kinds")?.let{a->List(a.length()){ContentKind.valueOf(a.getString(it))}.toSet()}
                ?:if(section=="ANIMATION")setOf(ContentKind.MOVIE,ContentKind.SERIES)else setOf(ContentKind.SERIES)
            require(kinds.isNotEmpty()&&kinds.all{it in setOf(ContentKind.MOVIE,ContentKind.SERIES)})
            Route(value.getString("path"),kinds,value.optString("pageParameter","sayfa"))
        }
        val cursor=input.optJSONObject("next")?.let(PluginWire::cursor)
        require(cursor==null||cursor.siteId==site.id)
        val cards=mutableListOf<Card>();val more=linkedMapOf<String,String>()
        var failure:Exception?=null;var success=false
        fun number(route:Route,value:String):Int? {
            val u=site.catalogUrl(value)?.toHttpUrl()?:return null
            val root=site.catalogUrl(route.path)?.toHttpUrl()?:return null
            if(root.queryParameterNames.any{u.queryParameterValues(it)!=root.queryParameterValues(it)})return null
            if((u.queryParameterNames-root.queryParameterNames-setOf(route.parameter)).isNotEmpty()||u.queryParameterValues(route.parameter).size>1)return null
            val path=u.encodedPath.trimEnd('/');val category=root.encodedPath.trimEnd('/')
            if(path==category)return if(route.parameter !in u.queryParameterNames)1 else u.queryParameter(route.parameter)?.toIntOrNull()?.takeIf{it in 1..100000}
            return path.takeIf{route.parameter !in u.queryParameterNames&&it.startsWith("$category/page/")}
                ?.removePrefix("$category/page/")?.toIntOrNull()?.takeIf{it in 2..100000}
        }
        for(route in routes) {
            if(host.cancelled())throw CancellationException()
            val raw=if(cursor==null)route.path else cursor.fields[route.path]?:continue
            val page=number(route,raw)?:throw DataFailure(FailureKind.PARSE,"Kategori devam bilgisi geçersiz","catalog-section")
            val url=site.catalogUrl(raw)?:throw DataFailure(FailureKind.PARSE,"Kategori adresi geçersiz","catalog-section")
            try {
                val response=JSONObject(host.request(JSONObject().put("url",url).put("referer",site.base+"/").toString()))
                val code=response.optInt("code",200)
                if(code !in 200..299)throw DataFailure(FailureKind.HTTP,"Kategori HTTP $code","catalog-section",code)
                val actual=response.getString("url")
                if(number(route,actual)!=page)throw DataFailure(FailureKind.PARSE,"Yanıt istenen kategoriye ait değil","catalog-section")
                val body=response.getString("body")
                val parsed=PluginWire.page(JSONObject(entry.call("parseList",JSONObject(input.toString()).put("url",actual).put("body",body).toString(),host)))
                val document=HtmlData.document(body,actual)
                val normalized=CatalogContent.catalog(AdultContent.listing(document,parsed,site))
                require(normalized.cards.all{it.ref.siteId==site.id})
                cards.addAll(normalized.cards.filter{it.ref.kind in route.kinds})
                fun next(candidate:String)=site.catalogUrl(candidate,actual)?.takeIf{number(route,it)==page+1}
                val link=parsed.next?.url?.let(::next)?:document.select("a[href]").firstNotNullOfOrNull{next(it.attr("href"))}
                if(link!=null)more[route.path]=link
                success=true
            } catch(e:CancellationException){throw e}
            catch(e:Exception){failure=e}
        }
        if(!success)failure?.let{throw it}
        return PluginWire.page(CatalogPage(cards.distinctBy{it.ref.id},
            more.values.firstOrNull()?.let{PageCursor(site.id,it,(cursor?.page?:1)+1,more)},
            if(failure==null)null else FilterCoverage(site.id,emptySet(),setOf("section"))))
    }
}
