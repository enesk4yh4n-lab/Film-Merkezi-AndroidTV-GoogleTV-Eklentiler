package app.filmmerkezi.tv.core

import kotlinx.coroutines.Dispatchers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Private adapter metadata. The host sends the effective site and its aliases. */
internal object Sites {
    private val byId = ConcurrentHashMap<String, SiteSpec>()
    private val changes = AtomicLong()
    val all: List<SiteSpec> get() = byId.values.toList()
    val revision: Long get() = changes.get()

    @Synchronized
    fun updateMetadata(site: SiteSpec) {
        val previous = byId[site.id]
        if (previous?.let { PluginWire.site(it).toString() } != PluginWire.site(site).toString()) {
            byId[site.id] = site
            changes.incrementAndGet()
        }
    }

    fun current(site: SiteSpec) = byId[site.id] ?: site

    fun get(id: String): SiteSpec = byId[id]
        ?: throw DataFailure(FailureKind.PARSE, "Bilinmeyen site kimliği", "site")

    fun forRecord(id: String, page: String): SiteSpec {
        val site = get(id)
        if (site.catalogUrl(page) == null) {
            throw DataFailure(FailureKind.PARSE, "Kayıt adresi eklentiye ait değil", "site")
        }
        return site
    }
}

internal object SiteAddresses {
    fun rebase(value: String, site: SiteSpec): String = site.catalogUrl(value) ?: value

    fun card(value: Card): Card {
        val site = Sites.get(value.ref.siteId)
        return value.copy(
            ref = value.ref.copy(pageUrl = rebase(value.ref.pageUrl, site)),
            poster = rebase(value.poster, site),
            seriesRef = value.seriesRef?.let { it.copy(pageUrl = rebase(it.pageUrl, Sites.get(it.siteId))) }
        )
    }

    fun userAgent(url: HttpUrl): String {
        val site = Sites.all.firstOrNull { url.host == it.base.toHttpUrl().host || url.host in it.catalogAliases }
        return site?.let { app.filmmerkezi.tv.SiteHttpPolicy.forProvider(it.id) }
            ?: app.filmmerkezi.tv.SiteHttpPolicy.defaultUserAgent(url)
    }
}

internal object PluginGateway {
    val parsing = Dispatchers.Default.limitedParallelism(1)
}
