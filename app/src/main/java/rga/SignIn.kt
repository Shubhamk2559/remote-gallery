package rga

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.util.Base64
import kotlinx.coroutines.*
import org.json.JSONObject

private fun stdB64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

private fun request(method: String, path: String, token: String = "", vararg fields: Pair<String, Any>): JSONObject {
    val reply = OkTransport().send(method, BuildConfig.SERVER_URL + path,
        if (token.isEmpty()) emptyMap() else mapOf("authorization" to "Bearer $token"),
        if (method == "GET") null else CloudApi.json(*fields).toByteArray())
    val json = JSONObject(reply.text)
    check(reply.status in 200..299) { json.optString("error", "HTTP ${reply.status}") }
    return json
}

private fun enrol(account: Account, token: String) {
    // A pairing with another server is never replaced. The same account and device enrol idempotently.
    check(account.device.isEmpty() || account.server == BuildConfig.SERVER_URL) { "This app is already paired elsewhere" }
    account.server = BuildConfig.SERVER_URL
    val reply = JSONObject(account.api().post("/enroll", CloudApi.json("name" to Build.MODEL,
        "pubkey" to account.publicIdentity, "boxkey" to CloudCrypto.encode(account.box().public)),
        mapOf("authorization" to "Bearer $token")))
    account.device = reply.getString("device")
    account.status = reply.getString("status")
}

class SignIn : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The recovery code must not appear in screenshots or the app switcher.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Form(Account(this)) } } }
    }
}

@Composable
private fun Form(account: Account) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val activity = androidx.compose.ui.platform.LocalContext.current as ComponentActivity

    fun run(action: () -> String) {
        busy = true
        scope.launch {
            message = try { withContext(Dispatchers.IO) { action() } } catch (e: Exception) { e.message ?: "Failed" }
            busy = false
        }
    }
    fun done() = if (account.status == "active") "Signed in. Open Remote Gallery." else "Waiting for approval. Approve this device in Devices on your first device."

    fun register(): String {
        require(password.length >= 10) { "Use at least 10 characters" }
        val token = request("POST", "/auth/register", "", "email" to email.trim(), "password" to AccountKeys.loginSecret(email, password)).getString("token")
        val master = AccountKeys.bytes(32)
        val recovery = AccountKeys.newRecoveryCode()
        // Shown before the uploads below, so a network failure cannot hide it.
        code = recovery
        val blob = stdB64(AccountKeys.wrap(AccountKeys.passwordKey(email, password), master)) + "." +
            stdB64(AccountKeys.wrap(AccountKeys.recoveryKey(recovery), master))
        request("PUT", "/vault", token, "version" to 1, "blob" to blob)
        request("PUT", "/recovery", token, "proof" to AccountKeys.resetProof(recovery))
        enrol(account, token)
        return "Write the recovery code on paper and keep it away from this phone. If you lose it and your password, your data cannot be recovered."
    }
    fun login(): String {
        val token = request("POST", "/auth/login", "", "email" to email.trim(), "password" to AccountKeys.loginSecret(email, password)).getString("token")
        val blob = request("GET", "/vault", token).getString("blob")
        AccountKeys.unwrap(AccountKeys.passwordKey(email, password), Base64.getDecoder().decode(blob.substringBefore(".")))
        enrol(account, token)
        return done()
    }
    fun reset(): String {
        require(password.length >= 10) { "Enter a new password of at least 10 characters" }
        val token = request("POST", "/auth/reset", "", "email" to email.trim(),
            "password" to AccountKeys.loginSecret(email, password), "proof" to AccountKeys.resetProof(code)).getString("token")
        val vault = request("GET", "/vault", token)
        val sealed = vault.getString("blob").substringAfter(".")
        val master = AccountKeys.unwrap(AccountKeys.recoveryKey(code), Base64.getDecoder().decode(sealed))
        request("PUT", "/vault", token, "version" to vault.getInt("version") + 1,
            "blob" to stdB64(AccountKeys.wrap(AccountKeys.passwordKey(email, password), master)) + "." + sealed)
        enrol(account, token)
        return "Password changed. " + done()
    }

    Column(Modifier.safeDrawingPadding().padding(24.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
        if (BuildConfig.SERVER_URL.isEmpty()) { Text("This build has no server yet, so sign-in is unavailable."); return@Column }
        OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true)
        OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
        Button({ run(::login) }, enabled = !busy) { Text("Sign in") }
        OutlinedButton({ run(::register) }, enabled = !busy) { Text("Create account") }
        OutlinedTextField(code, { code = it }, label = { Text("Recovery code") })
        TextButton({ run(::reset) }, enabled = !busy) { Text("Reset password with recovery code") }
        if (code.isNotEmpty()) SelectionContainer { Text(code) }
        Text(message)
        if (!busy && account.device.isNotEmpty()) Button({ activity.finish() }) { Text("Continue to gallery") }
    }
}
