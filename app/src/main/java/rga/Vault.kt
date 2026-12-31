package rga
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** This phone's cloud registration. Secrets are sealed with non-exportable Android Keystore keys. */
class Account(context: Context) {
 val ctx: Context = context.applicationContext
 private val prefs = ctx.getSharedPreferences("cloud", 0)
 private fun read(k: String) = prefs.getString(k, "")!!
 private fun write(k: String, v: String) { prefs.edit().putString(k, v).commit() }
 private fun flag(k: String, default: Boolean = false) = prefs.getBoolean(k, default)
 private fun setFlag(k: String, v: Boolean) { prefs.edit().putBoolean(k, v).commit() }

 var server get() = read("server"); set(v) = write("server", v)
 var device get() = read("device"); set(v) = write("device", v)
 var group get() = read("group"); set(v) = write("group", v)
 /** "", "pending" or "active". */
 var status get() = read("status"); set(v) = write("status", v)
 var ownerFingerprint get() = read("ownerPrint"); set(v) = write("ownerPrint", v)
 var sharing get() = flag("sharing"); set(v) = setFlag("sharing", v)
 var auto get() = flag("auto"); set(v) = setFlag("auto", v)
 var wifiOnly get() = flag("wifi", true); set(v) = setFlag("wifi", v)
 var paused get() = flag("paused"); set(v) = setFlag("paused", v)
 var selection get() = Selection.from(JSONObject(read("selection").ifEmpty { "{}" })); set(v) = write("selection", v.json().toString())
 /** Last /me reply, so the dashboard works offline. */
 var me get() = JSONObject(read("me").ifEmpty { "{}" }); set(v) = write("me", v.toString())
 val epoch get() = prefs.getInt("epoch", 1)

 private fun keystore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

 fun identity(): KeyPair {
  val ks = keystore()
  (ks.getKey("rg-identity", null) as PrivateKey?)?.let { return KeyPair(ks.getCertificate("rg-identity").publicKey, it) }
  return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
   initialize(KeyGenParameterSpec.Builder("rg-identity", KeyProperties.PURPOSE_SIGN)
    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256).build())
   generateKeyPair()
  }
 }

 private fun vaultKey(): SecretKey = (keystore().getKey("rg-vault", null) as SecretKey?) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
  init(KeyGenParameterSpec.Builder("rg-vault", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
   .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
  generateKey()
 }
 private fun putSecret(name: String, value: ByteArray) {
  val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, vaultKey()); updateAAD(name.toByteArray()) }
  write(name, Base64.getEncoder().encodeToString(c.iv + c.doFinal(value)))
 }
 private fun secret(name: String): ByteArray? {
  val stored = read(name)
  if (stored.isEmpty()) return null
  val all = Base64.getDecoder().decode(stored)
  return Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, vaultKey(), GCMParameterSpec(128, all, 0, 12)); updateAAD(name.toByteArray()); doFinal(all, 12, all.size - 12) }
 }

 /** Key-agreement key. Android 10/11 have no Keystore ECDH, so it is sealed rather than generated inside. */
 @Synchronized fun box(): KeyPair {
  secret("box")?.let { return KeyPair(CloudCrypto.publicKey(read("boxPublic")), KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(it))) }
  return CloudCrypto.newKeyPair().also { putSecret("box", it.private.encoded); write("boxPublic", CloudCrypto.encode(it.public)) }
 }
 @Synchronized fun galleryKey(): ByteArray = secret("gallery") ?: random(32).also { putSecret("gallery", it) }
 val hasGalleryKey get() = read("gallery").isNotEmpty()
 fun sourceKey(source: String) = secret("source-$source")
 fun setSourceKey(source: String, key: ByteArray) = putSecret("source-$source", key)

 val publicIdentity get() = CloudCrypto.encode(identity().public)
 val fingerprint get() = CloudCrypto.fingerprint(publicIdentity, CloudCrypto.encode(box().public))
 fun api() = CloudApi(server, identity().private, OkTransport(), device)

 fun syncSnapshot() = SyncState(JSONObject(read("sync").ifEmpty { "{}" })) {}
 /** The worker's live state. Nothing is written once sharing has been stopped. */
 fun syncState() = SyncState(JSONObject(read("sync").ifEmpty { "{}" })) { if (sharing) write("sync", it) }

 private fun name() = "${Build.MANUFACTURER} ${Build.MODEL}".take(40)

 fun createGroup(url: String, setupSecret: String) {
  server = requireNotNull(Invite.origin(url)) { "Enter an https:// server address without a path" }
  device = ""
  val reply = JSONObject(api().post("/groups", CloudApi.json("group" to "NURTURE", "name" to name(), "pubkey" to publicIdentity,
   "boxkey" to CloudCrypto.encode(box().public)), mapOf("x-setup" to setupSecret)))
  ownerFingerprint = fingerprint; device = reply.getString("device"); group = reply.getString("group"); status = "active"
 }
 fun join(invite: Invite) {
  server = invite.server; device = ""
  val reply = JSONObject(api().post("/join", CloudApi.json("invite" to invite.token, "name" to name(), "pubkey" to publicIdentity,
   "boxkey" to CloudCrypto.encode(box().public))))
  ownerFingerprint = invite.ownerFingerprint; device = reply.getString("device"); group = reply.getString("group"); status = "pending"
 }

 fun devices(): List<JSONObject> = me.optJSONArray("devices")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList()
 fun peer(id: String) = devices().firstOrNull { it.getString("id") == id }
 fun fingerprintOf(d: JSONObject) = CloudCrypto.fingerprint(d.getString("pubkey"), d.optString("boxkey"))

 /** Reloads membership and rejects a server whose keys do not match the invitation or device ids. */
 fun refresh() {
  val reply = try { JSONObject(api().get("/me")) } catch (e: ApiException) {
   if (e.status == 401 && e.message == "unknown device") { reset(); throw ApiException(401, "This phone was rejected or removed from the group") }
   throw e
  }
  if (reply.getString("status") == "active") {
   val list = reply.getJSONArray("devices")
   val all = (0 until list.length()).map { list.getJSONObject(it) }
   all.forEach { if (deviceId(it.getString("pubkey")) != it.getString("id")) throw SecurityException("The server sent a wrong device key") }
   val owner = all.first { it.getString("id") == reply.getString("owner") }
   if (fingerprintOf(owner) != ownerFingerprint) throw SecurityException("Owner key does not match the invitation. Do not share; leave this group.")
  }
  val before = devices().map { it.getString("id") }
  me = reply; status = reply.getString("status")
  (before - devices().map { it.getString("id") }.toSet()).forEach { forgetSource(it) }
  devices().filter { it.getString("id") != device && it.optInt("canView") != 1 && read("source-" + it.getString("id")).isNotEmpty() }
   .forEach { forgetSource(it.getString("id")) }
 }

 /** Removes everything cloud-only for a source. Files the user downloaded stay. */
 fun forgetSource(id: String) {
  prefs.edit().remove("source-$id").commit()
  File(ctx.filesDir, "index/$id.json").delete()
  File(ctx.cacheDir, "thumbs/$id").deleteRecursively(); File(ctx.cacheDir, "view/$id").deleteRecursively()
 }

 fun grant(viewer: JSONObject) {
  val id = viewer.getString("id")
  require(!viewer.isNull("boxkey") && deviceId(viewer.getString("pubkey")) == id) { "This device has no valid key" }
  val wrapped = CloudCrypto.wrap(galleryKey(), device, id, viewer.getString("boxkey"), identity().private)
  api().call("PUT", "/grants/$id", CloudApi.json("key" to wrapped).toByteArray())
 }

 /** Stops uploading at once, then deletes this phone's cloud copies and all viewing grants. */
 fun stopSharing() {
  sharing = false; auto = false
  Sync.cancel(ctx); Sync.awaitIdle()
  api().call("DELETE", "/media")
  prefs.edit().remove("sync").remove("gallery").putInt("epoch", epoch + 1).commit()
 }

 /** Forgets the registration. Downloaded files stay. */
 fun reset() {
  Sync.cancel(ctx)
  devices().forEach { forgetSource(it.getString("id")) }
  prefs.edit().clear().commit()
 }
}
