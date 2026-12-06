package com.lumiere.app.data

import com.lumiere.app.json.JSONArray
import com.lumiere.app.json.JSONException
import com.lumiere.app.json.JSONObject
import com.lumiere.app.online.hostOf
import com.lumiere.app.platform.formEncode
import com.lumiere.app.platform.pbkdf2Sha256
import com.lumiere.app.platform.sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The JSON, hashing and URL pieces the online metadata reads with, on Node and the JVM. */
class PureWebKitTest {

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    @Test
    fun sha256MatchesTheStandardVectors() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(sha256("abc".encodeToByteArray())))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", hex(sha256(ByteArray(0))))
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            hex(sha256("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray())),
        )
    }

    @Test
    fun pbkdf2MatchesRfcVectorsAndPinsCheck() {
        val p = "password".encodeToByteArray()
        val salt = "salt".encodeToByteArray()
        assertEquals("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b", hex(pbkdf2Sha256(p, salt, 1, 32)))
        assertEquals("ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43", hex(pbkdf2Sha256(p, salt, 2, 32)))
        val line = PinHash.hash("1234")
        assertTrue(PinHash.verify("1234", line))
        assertFalse(PinHash.verify("4321", line))
    }

    @Test
    fun theJsonLayerReadsLikeOrgJson() {
        val o = JSONObject("""{"name":"Harbour","year":"2019","count":12,"rating":7.5,"ok":true,"none":null,"list":[{"a":1},"x"]}""")
        assertEquals("Harbour", o.optString("name"))
        assertEquals("", o.optString("missing"))
        assertEquals("", o.optString("none"))
        assertTrue(o.isNull("none"))
        assertTrue(o.isNull("missing"))
        assertEquals(2019, o.optInt("year"))
        assertEquals(12L, o.optLong("count"))
        assertEquals(7.5, o.optDouble("rating"))
        assertTrue(o.optDouble("missing").isNaN())
        assertTrue(o.optBoolean("ok"))
        assertEquals("12", o.opt("count").toString())
        val list = o.optJSONArray("list")!!
        assertEquals(2, list.length())
        assertEquals(1, list.optJSONObject(0)!!.optInt("a"))
        assertNull(list.optJSONObject(1))
        assertFailsWith<JSONException> { o.getString("missing") }
        assertFailsWith<JSONException> { JSONObject("not json") }
        val built = JSONObject().put("t", "a\"b").put("n", 3).put("l", JSONArray().put(1).put("z"))
        assertEquals(JSONObject(built.toString()), built)
        assertFalse(built.has("gone"))
    }

    @Test
    fun formEncodingAndHosts() {
        assertEquals("Harbour+Notes+%C3%A9t%C3%A9%26x%3D1", formEncode("Harbour Notes été&x=1"))
        assertEquals("image.tmdb.org", hostOf("https://image.tmdb.org/t/p/w342/a.jpg"))
        assertEquals("static.tvmaze.com", hostOf("https://user@static.tvmaze.com:443/x"))
        assertNull(hostOf("not a url"))
    }
}
