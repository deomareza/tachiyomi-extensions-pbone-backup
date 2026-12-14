package eu.kanade.tachiyomi.revived.en.mangafire

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.Response

object MangaFireHelper {

    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    @Suppress("UNCHECKED_CAST")
    inline fun <reified T> Response.parseAs(): T = json.decodeFromString(body.string())

    inline fun <reified T : Any> List<*>.firstInstanceOrNull(): T? =
        filterIsInstance<T>().firstOrNull()
}
