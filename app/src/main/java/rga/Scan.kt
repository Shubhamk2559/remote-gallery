package rga
import com.journeyapps.barcodescanner.CaptureActivity
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Own subclass so the manifest can override the library's landscape-only scanner. */
class Scan : CaptureActivity()

/** Relay host if the text is a well-formed pairing code, otherwise null. */
fun codeHost(code: String): String? = runCatching {
 val p = code.trim().split("|")
 require(p.size == 3 && p[0].startsWith("wss://") && p[1].length >= 20)
 require(Base64.getUrlDecoder().decode(p[2]).size == 32)
 ("https://" + p[0].removePrefix("wss://")).toHttpUrlOrNull()!!.host
}.getOrNull()
