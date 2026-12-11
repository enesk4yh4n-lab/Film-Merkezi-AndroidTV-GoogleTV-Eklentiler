package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.Contracts
import app.filmmerkezi.tv.core.DataFailure
import app.filmmerkezi.tv.core.NewPipeYoutube
import app.filmmerkezi.tv.core.PluginWire
import app.filmmerkezi.tv.core.WebRequest
import app.filmmerkezi.tv.core.WebResponse
import app.filmmerkezi.tv.core.WebTransport
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginException
import app.filmmerkezi.tv.pluginapi.PluginHost
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class YoutubeComponent : Plugin {
    override fun call(operation: String, payload: String, host: PluginHost): String {
        if (operation == "describe") {
            return JSONObject().put("sdk", 3).put("serviceId", org.schabi.newpipe.extractor.ServiceList.YouTube.serviceId).toString()
        }
        require(operation == "resolve")
        val input = JSONObject(payload)
        val transport = object : WebTransport {
            override suspend fun request(request: WebRequest): WebResponse {
                if (host.cancelled()) throw java.util.concurrent.CancellationException()
                val arguments = JSONObject()
                    .put("url", request.url)
                    .put("referer", request.referer)
                    .put("method", request.method)
                    .put("fields", JSONObject(request.fields))
                    .put("body", request.body ?: JSONObject.NULL)
                    .put("headers", JSONObject(request.headers))
                    .put("timeoutMs", request.timeoutMs)
                    .put("byteLimit", request.byteLimit)
                val response = JSONObject(hostResult { host.request(arguments.toString()) })
                val headers = response.optJSONObject("headers") ?: JSONObject()
                return WebResponse(response.getString("url"), response.getString("body"),
                    response.getInt("code"), headers.keys().asSequence().associateWith(headers::getString))
            }
        }
        return try {
            runBlocking {
                val source = NewPipeYoutube(transport).resolve(
                    PluginWire.option(input.getJSONObject("option")), input.getString("url")
                )
                Contracts.source(source).toString()
            }
        } catch (failure: DataFailure) {
            throw PluginException(failure.kind.name, failure.message, failure.stage, failure.httpCode ?: 0)
        }
    }
}
