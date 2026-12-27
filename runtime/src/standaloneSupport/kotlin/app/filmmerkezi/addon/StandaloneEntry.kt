package app.filmmerkezi.addon

import app.filmmerkezi.addon.pilot.PilotEntry
import app.filmmerkezi.tv.SiteHttpPolicy
import app.filmmerkezi.tv.core.DataFailure
import app.filmmerkezi.tv.core.PluginWire
import app.filmmerkezi.tv.core.Sites
import app.filmmerkezi.tv.core.YoutubeStreams
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginException
import app.filmmerkezi.tv.pluginapi.PluginHost
import app.filmmerkezi.tv.pluginapi.PluginServiceHost
import org.json.JSONObject

/** The only boundary between the v3 adapter and the installed application. */
class StandaloneEntry : Plugin {
    private var implementation: Plugin? = null
    private var siteId: String? = null

    override fun call(operation: String, payload: String, host: PluginHost): String {
        try {
            val request = JSONObject(payload)
            val site = PluginWire.site(request.getJSONObject("site"))
            require(siteId == null || siteId == site.id) { "Eklenti site kimliği değişti" }
            Sites.updateMetadata(site)
            val entry = implementation ?: when (site.id) {
                "p002", "p003", "filmcibaba", "p005" -> PilotEntry()
                "p020" -> CanliDiziEntry()
                "p021" -> DizipalizmEntry()
                "p025" -> SinetopyaEntry()
                "p026" -> ArdaSporEntry()
                "c001" -> C001Entry()
                else -> BuiltinEntry()
            }.also { selected ->
                siteId = site.id
                implementation = selected
            }
            val adapted=makeHost(host,site.id)
            if(operation=="catalog.section")return PackageSections.read(request,entry,adapted).toString()
            val result = (if(operation=="iptvResolve")BuiltinEntry()else entry).call(operation, payload, adapted)
            if (operation == "detail" && site.id in setOf("ddizi", "p012")) {
                val detail = PluginWire.detail(JSONObject(result))
                return PluginWire.detail(detail.copy(options = YoutubeStreams.withHlsOptions(detail.options))).toString()
            }
            return result
        } catch (failure: DataFailure) {
            throw PluginException(failure.kind.name, failure.message, failure.stage, failure.httpCode ?: 0)
        }
    }

    internal fun makeHost(host: PluginHost, provider: String): PluginHost {
        val adapted = object : PluginHost by host {
        override fun request(payload: String): String {
            val request = JSONObject(payload)
            val headers = request.optJSONObject("headers") ?: JSONObject()
            if (headers.keys().asSequence().none { it.equals("User-Agent", ignoreCase = true) }) {
                headers.put("User-Agent", SiteHttpPolicy.forProvider(provider))
            }
            return hostResult { host.request(request.put("headers", headers).toString()) }
        }

        override fun resolver(dependencyId: String, operation: String, payload: String): String {
            return host.resolver(if (dependencyId == "youtube") "component-youtube" else dependencyId, operation, payload)
        }
        }
        // Keep optional SDK services visible through the legacy provider adapter.
        // An old host stays an old host; do not advertise services it cannot supply.
        if (host !is PluginServiceHost) return adapted
        return object : PluginServiceHost, PluginHost by adapted {
            override fun capabilities(): String = host.capabilities()
            override fun service(service: String, version: Int, method: String, payload: String): String {
                if (version == 1 && service == "network" && method == "request") return adapted.request(payload)
                if (version == 1 && service == "components" && method == "call") {
                    val request = JSONObject(payload)
                    return adapted.resolver(request.getString("id"), request.getString("operation"),
                        request.getJSONObject("payload").toString())
                }
                return host.service(service, version, method, payload)
            }
        }
    }
}
