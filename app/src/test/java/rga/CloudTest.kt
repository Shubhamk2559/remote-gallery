package rga
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class CloudTest {
 private val dir = Files.createTempDirectory("rg").toFile()
 private val key = random(32)
 private fun file(name: String, bytes: ByteArray) = File(dir, name).apply { writeBytes(bytes) }
 private fun seal(name: String, bytes: ByteArray) = File(dir, "sealed").apply { outputStream().use { CloudCrypto.encrypt(key, 1, name, file("plain", bytes), it) } }
 private fun open(name: String, sealed: ByteArray, k: ByteArray = key): ByteArray {
  val r = CloudCrypto.Reader(k, name, sealed.copyOf(CloudCrypto.HEADER))
  return (0 until r.count).map { i -> r.range(i).let { r.open(i, sealed.copyOfRange(it.first.toInt(), it.last.toInt() + 1)) } }.reduce { a, b -> a + b }
 }

 @Test fun encryptionRoundTripsAcrossChunkBoundaries() {
  for (n in listOf(0, 1, CloudCrypto.CHUNK, CloudCrypto.CHUNK + 1, 3 * CloudCrypto.CHUNK - 5)) {
   val bytes = random(n)
   assertArrayEquals(bytes, open("a/orig", seal("a/orig", bytes).readBytes()))
  }
 }
 @Test fun encryptionIsRepeatableForResume() = random(100).let { assertArrayEquals(seal("a/orig", it).readBytes(), seal("a/orig", it).readBytes()) }
 @Test fun rejectsTamperingSwappingAndWrongKey() {
  val sealed = seal("a/orig", random(CloudCrypto.CHUNK * 2)).readBytes()
  assertThrows(Exception::class.java) { open("b/orig", sealed) }
  assertThrows(Exception::class.java) { open("a/orig", sealed, random(32)) }
  assertThrows(Exception::class.java) { open("a/orig", sealed.copyOf().also { it[100] = (it[100] + 1).toByte() }) }
  assertThrows(Exception::class.java) { open("a/orig", sealed.copyOf().also { it[15] = (it[15] - 1).toByte() }) }
 }
 @Test fun galleryKeyReachesOnlyTheChosenViewerFromTheRealOwner() {
  val owner = CloudCrypto.newKeyPair(); val viewer = CloudCrypto.newKeyPair()
  val wrapped = CloudCrypto.wrap(key, "o", "v", CloudCrypto.encode(viewer.public), owner.private)
  assertArrayEquals(key, CloudCrypto.unwrap(wrapped, "o", "v", viewer, owner.public))
  assertThrows(Exception::class.java) { CloudCrypto.unwrap(wrapped, "o", "v", CloudCrypto.newKeyPair(), owner.public) }
  assertThrows(Exception::class.java) { CloudCrypto.unwrap(wrapped, "o", "v", viewer, CloudCrypto.newKeyPair().public) }
 }

 /** The Kotlin client against the real Node server: join, approve, consent, upload, view, revoke. */
 @Test fun worksAgainstTheRealServer() {
  val port = ServerSocket(0).use { it.localPort }
  val node = ProcessBuilder("node", File("../cloud/server.js").absolutePath).redirectErrorStream(true).redirectOutput(File(dir, "log")).apply {
   environment().putAll(mapOf("PORT" to "$port", "DATA_DIR" to File(dir, "data").path, "SETUP_SECRET" to "test-secret-123456"))
  }.start()
  try {
   val url = "http://127.0.0.1:$port"
   val http = OkTransport()
   var tries = 0
   while (runCatching { http.send("GET", "$url/health", emptyMap(), null).status }.getOrNull() != 200) { check(++tries < 100) { "server did not start" }; Thread.sleep(100) }
   val aId = CloudCrypto.newKeyPair(); val aBox = CloudCrypto.newKeyPair(); val bId = CloudCrypto.newKeyPair()
   val a = CloudApi(url, aId.private, http); val b = CloudApi(url, bId.private, http)
   fun field(json: String, name: String) = Regex("\"$name\":\"([^\"]*)\"").find(json)!!.groupValues[1]
   val group = b.post("/groups", CloudApi.json("group" to "NURTURE", "name" to "B \"quoted\"", "pubkey" to CloudCrypto.encode(bId.public)), mapOf("x-setup" to "test-secret-123456"))
   b.device = field(group, "device")
   a.device = field(a.post("/join", CloudApi.json("invite" to field(group, "invite"), "name" to "A", "pubkey" to CloudCrypto.encode(aId.public), "boxkey" to CloudCrypto.encode(aBox.public))), "device")
   assertThrows(ApiException::class.java) { a.get("/media?device=${b.device}") }
   b.post("/devices/${a.device}")

   val photo = random(3 * 1024 * 1024)
   val mediaKey = CloudCrypto.mediaKey(key, file("photo", photo))
   val name = "$mediaKey/orig"
   val sealed = seal(name, photo)
   b.upload(mediaKey, "orig", sealed)
   assertThrows(ApiException::class.java) { a.download(mediaKey, "orig", b.device) }
   val wrapped = CloudCrypto.wrap(key, b.device, a.device, CloudCrypto.encode(aBox.public), bId.private)
   b.call("PUT", "/grants/${a.device}", CloudApi.json("key" to wrapped).toByteArray())

   // B does nothing further: A reads the key and the media from the server alone.
   val got = CloudCrypto.unwrap(field(a.get("/me"), "wrapped"), b.device, a.device, aBox, bId.public)
   val r = CloudCrypto.Reader(got, name, a.download(mediaKey, "orig", b.device, 0L..CloudCrypto.HEADER - 1L))
   assertArrayEquals(photo.copyOfRange(CloudCrypto.CHUNK, 2 * CloudCrypto.CHUNK), r.open(1, a.download(mediaKey, "orig", b.device, r.range(1))))
   assertArrayEquals(photo, open(name, a.download(mediaKey, "orig", b.device), got))

   b.call("DELETE", "/grants/${a.device}")
   assertEquals(403, assertThrows(ApiException::class.java) { a.download(mediaKey, "orig", b.device) }.status)
  } finally { node.destroy(); node.waitFor(); dir.deleteRecursively() }
 }
}
