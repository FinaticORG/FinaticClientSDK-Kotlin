// Hand-written (kept out of generation via .openapi-generator-ignore): the stock template reads untyped
// numbers as Double; ExactNumberAdapterFactory keeps every digit (COV15-04).
package dev.finatic.client.infrastructure

import com.squareup.moshi.Moshi
import dev.finatic.client.ExactNumberAdapterFactory
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

object Serializer {
    @JvmStatic
    val moshiBuilder: Moshi.Builder = Moshi.Builder()
        .add(ExactNumberAdapterFactory)
        .add(OffsetDateTimeAdapter())
        .add(LocalDateTimeAdapter())
        .add(LocalDateAdapter())
        .add(UUIDAdapter())
        .add(ByteArrayAdapter())
        .add(URIAdapter())
        .add(KotlinJsonAdapterFactory())
        .add(BigDecimalAdapter())
        .add(BigIntegerAdapter())

    @JvmStatic
    val moshi: Moshi by lazy {
        moshiBuilder.build()
    }
}
