package rga
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LinkTest {
 private val code = "wss://x|room|${b64(random(32))}"
 private val sealed = Link(code, "host").seal(JSONObject().put("t", "res"), byteArrayOf(1, 2))
 @Test fun acceptsPairingCode() = assertEquals("relay.example", codeHost(" wss://relay.example|${b64(random(16))}|${b64(random(32))} "))
 @Test fun rejectsBadCodes() = listOf("NURTURE", "https://x.com", "wss://x|room|key", "wss://x|${b64(random(16))}|!!").forEach { assertNull(codeHost(it)) }
 @Test fun roundTrip() = assertArrayEquals(byteArrayOf(1, 2), Link(code, "guest").read(sealed.toByteString()).second)
 @Test(expected = Exception::class) fun rejectsReflection() { Link(code, "host").read(sealed.toByteString()) }
 @Test(expected = Exception::class) fun rejectsTampering() { sealed[20] = (sealed[20] + 1).toByte(); Link(code, "guest").read(sealed.toByteString()) }
}
