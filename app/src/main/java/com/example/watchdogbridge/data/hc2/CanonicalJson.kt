package com.example.watchdogbridge.data.hc2

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import java.math.BigDecimal
import java.security.MessageDigest

/**
 * hc/2 canonical JSON and digests (contracts/hc-2/canonical.json):
 * sorted object keys by Unicode scalar value, no whitespace, literal non-ASCII,
 * plain decimals without trailing fractional zeroes, zero for negative zero,
 * NUL rejected. SHA-256 lowercase hex.
 */
object CanonicalJson {
    fun canonical(element: JsonElement): String = StringBuilder().also { write(element, it) }.toString()

    private fun write(element: JsonElement, out: StringBuilder) {
        when {
            element.isJsonNull -> out.append("null")
            element.isJsonPrimitive -> {
                val primitive = element.asJsonPrimitive
                when {
                    primitive.isBoolean -> out.append(if (primitive.asBoolean) "true" else "false")
                    primitive.isNumber -> out.append(number(primitive.asNumber.toString()))
                    else -> writeString(primitive.asString, out)
                }
            }
            element.isJsonArray -> {
                out.append('[')
                val array = element.asJsonArray
                for (index in 0 until array.size()) {
                    if (index > 0) out.append(',')
                    write(array[index], out)
                }
                out.append(']')
            }
            element.isJsonObject -> {
                out.append('{')
                val entries = element.asJsonObject.entrySet().toList()
                    .sortedWith { left, right -> compareScalars(left.key, right.key) }
                entries.forEachIndexed { index, entry ->
                    if (index > 0) out.append(',')
                    writeString(entry.key, out)
                    out.append(':')
                    write(entry.value, out)
                }
                out.append('}')
            }
            else -> throw IllegalArgumentException("Unsupported JSON element")
        }
    }

    private fun compareScalars(left: String, right: String): Int {
        val a = left.codePoints().toArray()
        val b = right.codePoints().toArray()
        for (index in 0 until minOf(a.size, b.size)) {
            if (a[index] != b[index]) return a[index].compareTo(b[index])
        }
        return a.size.compareTo(b.size)
    }

    internal fun number(literal: String): String {
        val value = try {
            BigDecimal(literal)
        } catch (error: NumberFormatException) {
            throw IllegalArgumentException("Invalid JSON number")
        }
        if (value.compareTo(BigDecimal.ZERO) == 0) return "0"
        return value.stripTrailingZeros().toPlainString()
    }

    private fun writeString(value: String, out: StringBuilder) {
        require(!value.contains('\u0000')) { "NUL is not allowed in canonical JSON" }
        out.append('"')
        for (char in value) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (char < ' ') out.append("\\u").append(String.format("%04x", char.code)) else out.append(char)
            }
        }
        out.append('"')
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Server window digest: SHA-256 of the sorted per-record digests as canonical array. */
    fun windowDigest(records: List<JsonElement>): String {
        val hashes = records.map { sha256Hex(canonical(it)) }.sorted()
        val array = JsonArray()
        hashes.forEach { array.add(JsonPrimitive(it)) }
        return sha256Hex(canonical(array))
    }
}
