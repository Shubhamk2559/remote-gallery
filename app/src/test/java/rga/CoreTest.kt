package rga
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
 private val dir = Files.createTempDirectory("rg").toFile()
 private val key = random(32)
 private var node: Process? = null
 @After fun clean() { node?.destroy(); node?.waitFor(); dir.deleteRecursively() }

 @Test fun invitationRoundTripsAndRejectsUnsafeInput() {
  val invite = Invite("https://cloud.example:8443", "ab".repeat(16), "00001 00002 00003 00004 00005 65535")
  assertEquals(invite, Invite.parse(invite.encode()))
  val token = "ab".repeat(16); val print = "00001-00002-00003-00004-00005-00006"
  listOf("NURTURE", "rgc1|http://x.example|$token|$print", "rgc1|https://x.example/path|$token|$print",
   "rgc1|https://u:p@x.example|$token|$print", "rgc1|https://x.example|NURTURE|$print", "rgc1|https://x.example|$token|1")
   .forEach { assertNull(it, Invite.parse(it)) }
 }

 @Test fun permissionStates() {
  assertEquals(Access.FULL, mediaAccess(33, true, true, false, false))
  assertEquals(Access.PARTIAL, mediaAccess(34, false, false, true, false))
  assertEquals(Access.PARTIAL, mediaAccess(33, true, false, false, false))
  assertEquals(Access.NONE, mediaAccess(34, false, false, false, true))
  assertEquals(Access.FULL, mediaAccess(30, false, false, false, true))
 }

 private fun item(id: Long, album: String = "Camera", modified: Long = 1) = LocalItem(id, false, "$id.jpg", album, 10, modified)

 @Test fun albumAndItemSelection() {
  val all = listOf(item(1), item(2), item(3, "Other"))
  var s = Selection().setAlbum("Camera", true, all)
  assertEquals(2, s.count(all))
  s = s.toggle(all[0]); assertEquals(1, s.count(all))
  assertTrue("later files in a selected album", s.has("Camera", "i9"))
  s = s.toggle(all[2]); assertEquals(2, s.count(all))
  assertEquals(s, Selection.from(JSONObject(s.json().toString())))
  assertEquals(1, s.setAlbum("Camera", false, all).count(all))
  assertEquals(0, Selection().count(all))
 }

 private class FakePhone(var list: List<LocalItem>?, val bytes: MutableMap<Long, ByteArray>) : Phone {
  val order = mutableListOf<String>()
  override fun items() = list
  override fun original(item: LocalItem, into: File) { order += item.ref; into.writeBytes(bytes.getValue(item.id)) }
  override fun thumbnail(item: LocalItem, into: File) = into.writeBytes("t${item.id}".toByteArray())
 }

 /** Real server, two devices: queue, dedupe, retry, listing, offline copy, deselect, pause, revoke. */
 @Test fun syncAndGalleryAgainstTheRealServer() {
  val port = ServerSocket(0).use { it.localPort }
  node = ProcessBuilder("node", File("../cloud/server.js").absolutePath).redirectErrorStream(true).redirectOutput(File(dir, "log")).apply {
   environment().putAll(mapOf("PORT" to "$port", "DATA_DIR" to File(dir, "data").path, "SETUP_SECRET" to "test-secret-123456"))
  }.start()
  val url = "http://127.0.0.1:$port"
  val net = OkTransport()
  var tries = 0
  while (runCatching { net.send("GET", "$url/health", emptyMap(), null).status }.getOrNull() != 200) { check(++tries < 100); Thread.sleep(100) }
  var offline = false; val sent = mutableListOf<String>()
  val flaky = Transport { m, u, h, b -> if (offline && m == "PATCH") throw IOException("offline"); if (m == "PUT") sent += u.removePrefix(url); net.send(m, u, h, b) }

  val owner = CloudCrypto.newKeyPair(); val viewer = CloudCrypto.newKeyPair()
  val a = CloudApi(url, owner.private, flaky, pause = {}); val b = CloudApi(url, viewer.private, net, pause = {})
  val group = JSONObject(a.post("/groups", CloudApi.json("group" to "NURTURE", "name" to "A", "pubkey" to CloudCrypto.encode(owner.public)), mapOf("x-setup" to "test-secret-123456")))
  a.device = group.getString("device"); assertEquals(a.device, deviceId(CloudCrypto.encode(owner.public)))
  b.device = JSONObject(b.post("/join", CloudApi.json("invite" to group.getString("invite"), "name" to "B", "pubkey" to CloudCrypto.encode(viewer.public)))).getString("device")

  val big = random(CloudCrypto.CHUNK * 2 + 7)
  val phone = FakePhone(listOf(item(1), item(2), item(3, "Other")), mutableMapOf(1L to big, 2L to big.copyOf(), 3L to random(5)))
  var saved = ""; val state = SyncState(JSONObject()) { saved = it }
  var allowed = true
  val engine = SyncEngine(a, key, 1, phone, state, File(dir, "work"), { allowed })
  val camera = Selection(albums = setOf("Camera"))

  offline = true
  assertEquals(Outcome.RETRY, engine.run(camera)); assertEquals(2, state.failed.length()); assertEquals(0, state.lastSuccess)
  offline = false; sent.clear()
  assertEquals(Outcome.DONE, engine.run(camera))
  assertEquals("identical files upload once", 2, sent.size)
  assertTrue("thumbnail first", sent[0].endsWith("/thumb") && sent[1].endsWith("/orig"))
  assertEquals(2, SyncState(JSONObject(saved)) {}.uploaded.length())
  sent.clear(); assertEquals(Outcome.DONE, engine.run(camera)); assertTrue("incremental", sent.isEmpty())

  assertThrows(ApiException::class.java) { b.get("/media?device=${a.device}") }
  a.post("/devices/${b.device}"); a.call("PUT", "/grants/${b.device}")
  val index = RemoteIndex()
  while (index.apply(JSONObject(b.get("/media?device=${a.device}&after=${index.after}")))) {}
  val remote = index.items(key)
  assertEquals(1, remote.size); assertEquals("Camera", remote[0].album)

  val cloud = CloudObject(b, a.device, remote[0].key, "orig", key)
  val tail = ByteArray(7); assertEquals(7, cloud.read(CloudCrypto.CHUNK * 2L, tail, 0, 100)); assertArrayEquals(big.copyOfRange(CloudCrypto.CHUNK * 2, big.size), tail)
  val target = File(dir, "offline/x")
  File(dir, "offline").mkdirs(); File(target.path + ".part").writeBytes(big.copyOf(CloudCrypto.CHUNK + 100))
  cloud.saveTo(target); assertArrayEquals("resumed download", big, target.readBytes())

  // One of two identical files deselected: the cloud copy stays. Both deselected: it goes.
  engine.run(camera.toggle(item(1))); assertEquals(1, state.keys().size)
  phone.list = null; assertEquals(Outcome.NO_PERMISSION, engine.run(Selection())); assertEquals("nothing deleted without permission", 1, state.keys().size)
  phone.list = listOf(item(3, "Other"))
  allowed = false; phone.order.clear()
  assertEquals(Outcome.STOPPED, engine.run(Selection(albums = setOf("Other")))); assertTrue(phone.order.isEmpty())
  allowed = true; assertEquals(Outcome.DONE, engine.run(Selection()))
  assertEquals(0, state.keys().size)
  while (index.apply(JSONObject(b.get("/media?device=${a.device}&after=${index.after}")))) {}
  assertTrue(index.items(key).isEmpty())

  a.call("DELETE", "/devices/${b.device}")
  assertEquals(401, assertThrows(ApiException::class.java) { b.get("/me") }.status)
  assertArrayEquals("offline copy remains", big, target.readBytes())
 }
}
