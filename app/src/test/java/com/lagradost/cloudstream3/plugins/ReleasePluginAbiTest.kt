package com.lagradost.cloudstream3.plugins

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class ReleasePluginAbiTest {
    @Test
    fun `release apks preserve Kotlin runtime ABI required by cs3 plugins`() {
        val variants = listOf(
            "stableStandard/release/app-stable-standard-universal-release.apk",
            "stableQ10Lite/release/app-stable-q10Lite-universal-release.apk"
        )
        val requiredDescriptors = listOf(
            "Lkotlin/collections/SetsKt;",
            "Lkotlin/collections/CollectionsKt;",
            "Lkotlin/collections/MapsKt;",
            "Lkotlin/collections/ArraysKt;",
            "Lkotlin/text/StringsKt;",
            "Lkotlin/ranges/RangesKt;",
            "Lkotlin/LazyKt;",
            "Lkotlin/TuplesKt;",
            "Lkotlin/ResultKt;",
            "Lkotlin/coroutines/jvm/internal/SpillingKt;",
            "Lkotlinx/coroutines/BuildersKt;",
            "Lkotlinx/serialization/SerializersKt;",
            "Lcom/fasterxml/jackson/core/type/TypeReference;",
            "Lcom/fasterxml/jackson/databind/ObjectMapper;",
            "Lcom/fasterxml/jackson/databind/json/JsonMapper;",
            "Lcom/lagradost/nicehttp/NiceResponse;",
            "Lcom/lagradost/nicehttp/Requests;",
            "Lcom/lagradost/nicehttp/ResponseParser;",
            "Lokhttp3/HttpUrl;",
            "Lokhttp3/Interceptor\$Chain;",
            "Lokhttp3/MediaType;",
            "Lokhttp3/MediaType\$Companion;",
            "Lokhttp3/Request;",
            "Lokhttp3/RequestBody;",
            "Lokhttp3/RequestBody\$Companion;",
            "Lokhttp3/Response;",
            "Lokhttp3/Response\$Builder;",
            "Lokhttp3/ResponseBody;",
            "Lokhttp3/ResponseBody\$Companion;",
            "Lokio/Buffer;",
            "Lokio/BufferedSource;",
            "Lorg/jsoup/nodes/Document;",
            "Lorg/jsoup/nodes/Element;",
            "Lorg/jsoup/select/Elements;"
        )

        variants.forEach { variant ->
            val apk = sequenceOf(
                File(System.getProperty("user.dir"), "app/build/outputs/apk/$variant"),
                File(System.getProperty("user.dir"), "build/outputs/apk/$variant")
            ).firstOrNull(File::isFile)

            assertTrue("Build release APKs before running this ABI regression test", apk != null)

            val dexFiles = ZipFile(apk!!).use { zip ->
                zip.entries().asSequence()
                    .filter { it.name.matches(Regex("classes\\d*\\.dex")) }
                    .map { zip.getInputStream(it).use { stream -> stream.readBytes() } }
                    .toList()
            }

            val missing = requiredDescriptors.filterNot { descriptor ->
                val bytes = descriptor.toByteArray(Charsets.UTF_8)
                dexFiles.any { it.contains(bytes) }
            }

            assertTrue(
                "$variant is missing plugin runtime ABI classes: ${missing.joinToString()}",
                missing.isEmpty()
            )
        }
    }

    private fun ByteArray.contains(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false

        search@ for (start in 0..size - needle.size) {
            for (offset in needle.indices) {
                if (this[start + offset] != needle[offset]) continue@search
            }
            return true
        }
        return false
    }
}
