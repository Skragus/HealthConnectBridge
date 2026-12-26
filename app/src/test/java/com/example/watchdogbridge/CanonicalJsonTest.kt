package com.example.watchdogbridge

import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Matches ContextKernel contracts/hc-2/canonical.json exactly. */
class CanonicalJsonTest {
    @Test
    fun canonicalVectorMatchesServerContract() {
        val input = """{"z":[null,1.20],"a":0.12345678901234567890123456789}"""
        val expected = """{"a":0.12345678901234567890123456789,"z":[null,1.2]}"""
        assertEquals(expected, CanonicalJson.canonical(JsonParser.parseString(input)))
    }

    @Test
    fun sleepFixtureRequestDigestMatchesServerContract() {
        assertEquals(
            "1f72a1ff30cb35b978dc2bbc5c82e5e3a1bca6f141bc4aa35a2d0addaa424ba5",
            CanonicalJson.sha256Hex(CanonicalJson.canonical(JsonParser.parseString(SLEEP_FIXTURE))),
        )
    }

    @Test
    fun numbersArePlainDecimalsWithoutTrailingZeros() {
        assertEquals("1", CanonicalJson.number("1.0"))
        assertEquals("0", CanonicalJson.number("0.0"))
        assertEquals("0", CanonicalJson.number("-0.0"))
        assertEquals("1000", CanonicalJson.number("1e3"))
        assertEquals("82.5", CanonicalJson.number("82.50"))
        assertEquals("987", CanonicalJson.number("987"))
        assertThrows(IllegalArgumentException::class.java) { CanonicalJson.number("NaN") }
    }

    @Test
    fun stringsEscapeControlsAndKeepNonAsciiLiteral() {
        val text = "a\"b\\c\n\u0001é"
        assertEquals("\"a\\\"b\\\\c\\n\\u0001é\"", CanonicalJson.canonical(JsonPrimitive(text)))
        assertThrows(IllegalArgumentException::class.java) {
            CanonicalJson.canonical(JsonPrimitive("bad\u0000"))
        }
    }

    @Test
    fun windowDigestIsOrderIndependentAndDetectsChanges() {
        val first = JsonParser.parseString("""{"metadata":{"id":"a"},"count":1}""")
        val second = JsonParser.parseString("""{"metadata":{"id":"b"},"count":2}""")
        val forward = CanonicalJson.windowDigest(listOf(first, second))
        val reverse = CanonicalJson.windowDigest(listOf(second, first))
        assertEquals(forward, reverse)
        val changed = JsonParser.parseString("""{"metadata":{"id":"b"},"count":3}""")
        assertNotEquals(forward, CanonicalJson.windowDigest(listOf(first, changed)))
        val empty = JsonArray()
        assertEquals(CanonicalJson.sha256Hex("[]"), CanonicalJson.windowDigest(emptyList()))
    }

    companion object {
        const val SLEEP_FIXTURE = """{
  "contract": "hc/2",
  "device": "test-install",
  "epoch": "store-A",
  "type": "SleepSessionRecord",
  "captured_at": "2026-09-13T01:00:00Z",
  "start": "2026-09-12T00:00:00Z",
  "end": "2026-09-13T00:00:00Z",
  "actual_start": "2026-09-12T00:00:00Z",
  "actual_end": "2026-09-13T00:00:00Z",
  "state": "complete",
  "request_id": "sleep",
  "records": [
    {
      "metadata": {
        "id": "night",
        "clientRecordVersion": 1,
        "dataOrigin": {
          "packageName": "test.writer"
        },
        "device": {
          "type": 1,
          "model": "test-sensor"
        }
      },
      "startTime": "2026-09-12T01:00:00.000000123Z",
      "endTime": "2026-09-12T07:00:00Z",
      "notes": null,
      "stages": [
        {
          "startTime": "2026-09-12T01:00:00.000000123Z",
          "endTime": "2026-09-12T02:00:00Z",
          "stage": 4
        },
        {
          "startTime": "2026-09-12T02:00:00Z",
          "endTime": "2026-09-12T07:00:00Z",
          "stage": 987
        }
      ]
    }
  ]
}"""
    }
}
