// Hand-written (not generated).
package dev.finatic.client

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import okio.Buffer
import java.lang.reflect.Type
import java.math.BigDecimal

/**
 * The decimal rule (COV15-04): money, price, quantity, balance, fee and rate values never pass through a
 * binary double. Untyped JSON (`Any`, freeform maps such as balance and transaction rows, realtime event
 * maps) reads a whole number as [Long] and any other number as [BigDecimal], and writes a [BigDecimal] as a
 * plain JSON number with every digit.
 */
internal object ExactJson {
    /** Reads one JSON value: Map, List, String, Boolean, Long (whole number that fits), BigDecimal or null. */
    fun readValue(reader: JsonReader): Any? = when (reader.peek()) {
        JsonReader.Token.BEGIN_OBJECT -> {
            val map = LinkedHashMap<String, Any?>()
            reader.beginObject()
            while (reader.hasNext()) map[reader.nextName()] = readValue(reader)
            reader.endObject()
            map
        }
        JsonReader.Token.BEGIN_ARRAY -> {
            val list = ArrayList<Any?>()
            reader.beginArray()
            while (reader.hasNext()) list += readValue(reader)
            reader.endArray()
            list
        }
        JsonReader.Token.STRING -> reader.nextString()
        JsonReader.Token.BOOLEAN -> reader.nextBoolean()
        JsonReader.Token.NUMBER -> {
            val raw = reader.nextString()
            raw.toLongOrNull() ?: BigDecimal(raw)
        }
        JsonReader.Token.NULL -> reader.nextNull<Any?>()
        else -> throw IllegalStateException("unexpected JSON token")
    }

    fun parse(text: String): Any? = readValue(JsonReader.of(Buffer().writeUtf8(text)))
}

/** Moshi factory for `Any`: exact numbers on read, plain-digit [BigDecimal] on write. */
internal object ExactNumberAdapterFactory : JsonAdapter.Factory {
    override fun create(type: Type, annotations: Set<Annotation>, moshi: Moshi): JsonAdapter<*>? {
        if (type != Any::class.java || annotations.isNotEmpty()) return null
        val delegate = moshi.nextAdapter<Any>(this, type, annotations)
        return object : JsonAdapter<Any>() {
            override fun fromJson(reader: JsonReader): Any? = ExactJson.readValue(reader)
            override fun toJson(writer: JsonWriter, value: Any?) {
                if (value is BigDecimal) {
                    writer.valueSink().use { it.writeUtf8(value.toPlainString()) }
                } else if (value is Double || value is Float) {
                    // a native float in a body is accepted for compatibility: shortest round-trip digits, exact number
                    val exact = if (value is Float) Decimals.of(value) else Decimals.of(value as Double)
                    writer.valueSink().use { it.writeUtf8(exact.toPlainString()) }
                } else {
                    delegate.toJson(writer, value)
                }
            }
        }
    }
}
