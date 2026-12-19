package eu.kanade.tachiyomi.network

import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

// Unit-test stand-ins: the extension library's request helpers throw "Stub!" on the JVM.
fun GET(url: String, headers: Headers = Headers.Builder().build(), cache: CacheControl = CacheControl.Builder().build()): Request =
    GET(url.toHttpUrl(), headers, cache)

fun GET(url: HttpUrl, headers: Headers = Headers.Builder().build(), cache: CacheControl = CacheControl.Builder().build()): Request =
    Request.Builder().url(url).headers(headers).cacheControl(cache).build()
