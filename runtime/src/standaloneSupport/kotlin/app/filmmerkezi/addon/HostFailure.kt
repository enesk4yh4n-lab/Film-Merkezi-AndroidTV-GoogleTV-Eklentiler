package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.DataFailure
import app.filmmerkezi.tv.core.FailureKind
import app.filmmerkezi.tv.pluginapi.PluginException

internal inline fun <T> hostResult(request: () -> T): T = try {
    request()
} catch (failure: PluginException) {
    val kind = FailureKind.entries.firstOrNull { it.name == failure.kind } ?: FailureKind.PARSE
    throw DataFailure(kind, failure.message.orEmpty(), failure.stage, failure.httpCode.takeIf { it > 0 })
}
