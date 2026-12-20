package dev.parthd.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.longOrNull
import java.math.BigDecimal
import java.math.BigInteger

@Serializable(with = NonBlankStringSerializer::class)
@JvmInline
value class NonBlankString(val value: String) {
    init {
        require(value.isNotBlank()) { "NonBlankString must not be blank" }
    }

    override fun toString(): String = value

    companion object {
        fun of(raw: String?): NonBlankString? = raw?.takeIf { it.isNotBlank() }?.let(::NonBlankString)
    }
}

/** Wire strings where blank or whitespace-only values mean absent and decode as `null`. */
typealias NullableNonBlankString = @Serializable(with = NullableNonBlankStringSerializer::class) NonBlankString?

object NonBlankStringSerializer : KSerializer<NonBlankString> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.parthd.protocol.NonBlankString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): NonBlankString {
        val raw = if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw SerializationException("Expected non-blank string, got $element")
        } else {
            decoder.decodeString()
        }
        return NonBlankString.of(raw) ?: throw SerializationException("Expected non-blank string")
    }

    override fun serialize(encoder: Encoder, value: NonBlankString) = encoder.encodeString(value.value)
}

@OptIn(ExperimentalSerializationApi::class)
object NullableNonBlankStringSerializer : KSerializer<NonBlankString?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.parthd.protocol.NullableNonBlankString", PrimitiveKind.STRING).nullable

    override fun deserialize(decoder: Decoder): NonBlankString? {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonNull) return null
            val content = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw SerializationException("Expected string or null, got $element")
            return NonBlankString.of(content)
        }
        if (!decoder.decodeNotNullMark()) return decoder.decodeNull()
        return NonBlankString.of(decoder.decodeString())
    }

    override fun serialize(encoder: Encoder, value: NonBlankString?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value.value)
    }
}

/** Drops malformed or blank-value options so one bad entry cannot fail the enclosing permission request. */
object ValidPermissionOptionsSerializer : KSerializer<List<PermissionOption>> {
    private val delegate = ListSerializer(PermissionOption.serializer())

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun deserialize(decoder: Decoder): List<PermissionOption> {
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val element = jsonDecoder.decodeJsonElement()
        val array = element as? JsonArray
            ?: throw SerializationException("Expected array of permission options, got $element")
        return array.mapNotNull { item ->
            try {
                jsonDecoder.json.decodeFromJsonElement(PermissionOption.serializer(), item)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    override fun serialize(encoder: Encoder, value: List<PermissionOption>) =
        delegate.serialize(encoder, value)
}

/** Real daemons sometimes emit fractional epoch numbers (for example `1793031051857.0483`). */
object EpochLongSerializer : KSerializer<Long> {
    private val minLong = BigInteger.valueOf(Long.MIN_VALUE)
    private val maxLong = BigInteger.valueOf(Long.MAX_VALUE)
    private val minExclusive = BigDecimal.valueOf(Long.MIN_VALUE).subtract(BigDecimal.ONE)
    private val maxExclusive = BigDecimal.valueOf(Long.MAX_VALUE).add(BigDecimal.ONE)

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.parthd.protocol.EpochLong", PrimitiveKind.LONG)

    override fun deserialize(decoder: Decoder): Long {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            val primitive = element as? JsonPrimitive
                ?: throw SerializationException("Expected numeric timestamp, got $element")
            if (primitive.isString) {
                throw SerializationException("Expected numeric timestamp, got string $primitive")
            }
            primitive.longOrNull?.let { return it }
            val decimal = primitive.content.toBigDecimalOrNull()
                ?: throw SerializationException("Invalid numeric timestamp: $primitive")
            if (decimal.compareTo(minExclusive) <= 0 || decimal.compareTo(maxExclusive) >= 0) {
                throw SerializationException("Numeric timestamp out of Long range: $primitive")
            }
            if (decimal.abs().compareTo(BigDecimal.ONE) < 0) return 0L
            // BigInteger.longValueExact() requires Android API 31 (minSdk is 26); range-check then toLong().
            val integer = decimal.toBigInteger()
            if (integer < minLong || integer > maxLong) {
                throw SerializationException("Numeric timestamp out of Long range: $primitive")
            }
            return integer.toLong()
        }
        return decoder.decodeLong()
    }

    override fun serialize(encoder: Encoder, value: Long) = encoder.encodeLong(value)
}

typealias WireTimestamp = @Serializable(with = EpochLongSerializer::class) Long

/**
 * Exact numeric pagination cursor (for example `1700000800` or `100.8`) preserved verbatim across
 * decode and re-encode so fractional cursors never truncate and skip rows between pages.
 */
@Serializable(with = WireCursorSerializer::class)
@JvmInline
value class WireCursor(val raw: JsonPrimitive) : Comparable<WireCursor> {
    init {
        require(isValidNumericToken(raw)) { "WireCursor must be a finite JSON number, got $raw" }
    }

    constructor(value: Long) : this(JsonPrimitive(value))

    constructor(token: String) : this(jsonNumberPrimitive(token))

    val token: String get() = raw.content

    override fun compareTo(other: WireCursor): Int =
        raw.content.toBigDecimal().compareTo(other.raw.content.toBigDecimal())

    override fun toString(): String = raw.content

    companion object {
        private val jsonNumber = Regex("""^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$""")

        internal fun isValidNumericToken(primitive: JsonPrimitive): Boolean =
            !primitive.isString &&
                primitive !is JsonNull &&
                jsonNumber.matches(primitive.content) &&
                primitive.content.toBigDecimalOrNull() != null

        @OptIn(ExperimentalSerializationApi::class)
        private fun jsonNumberPrimitive(token: String): JsonPrimitive {
            require(jsonNumber.matches(token) && token.toBigDecimalOrNull() != null) {
                "WireCursor must be a finite JSON number, got $token"
            }
            return JsonUnquotedLiteral(token)
        }
    }
}

object WireCursorSerializer : KSerializer<WireCursor> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.parthd.protocol.WireCursor", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): WireCursor {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            val primitive = element as? JsonPrimitive
                ?: throw SerializationException("Expected numeric cursor, got $element")
            if (!WireCursor.isValidNumericToken(primitive)) {
                throw SerializationException("Expected numeric cursor, got $primitive")
            }
            return WireCursor(primitive)
        }
        val raw = decoder.decodeString()
        return try {
            WireCursor(raw)
        } catch (e: IllegalArgumentException) {
            throw SerializationException(e.message ?: "Expected numeric cursor", e)
        }
    }

    override fun serialize(encoder: Encoder, value: WireCursor) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(value.raw)
        } else {
            encoder.encodeString(value.token)
        }
    }
}

fun String.codePointSafeEnd(maxChars: Int): Int {
    val limit = maxChars.coerceIn(0, length)
    return if (limit in 1 until length && Character.isSurrogatePair(this[limit - 1], this[limit])) limit - 1 else limit
}

fun String.codePointSafeStart(index: Int): Int {
    val pos = index.coerceIn(0, length)
    return if (pos in 1 until length && Character.isSurrogatePair(this[pos - 1], this[pos])) pos + 1 else pos
}

fun String.truncateCodePoints(maxChars: Int, ellipsis: String = "\u2026"): String {
    require(maxChars >= 0) { "maxChars must be non-negative" }
    if (length <= maxChars) return this
    if (maxChars == 0) return ellipsis
    return substring(0, codePointSafeEnd(maxChars)) + ellipsis
}
