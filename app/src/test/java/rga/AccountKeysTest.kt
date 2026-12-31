package rga

import org.junit.Assert.*
import org.junit.Test

class AccountKeysTest {
    @Test fun recoveryRestoresTheSameMasterKey() {
        val master = AccountKeys.bytes(32)
        val code = AccountKeys.newRecoveryCode()
        val saved = AccountKeys.wrap(AccountKeys.recoveryKey(code), master)
        assertArrayEquals(master, AccountKeys.unwrap(AccountKeys.recoveryKey(code.lowercase().replace("-", " ")), saved))
        assertThrows(Exception::class.java) { AccountKeys.unwrap(AccountKeys.recoveryKey(AccountKeys.newRecoveryCode()), saved) }
    }
    @Test fun loginSecretDiffersFromWrappingKey() {
        val wrapKey = java.util.Base64.getEncoder().encodeToString(AccountKeys.passwordKey("a@b.co", "long password"))
        assertNotEquals(wrapKey, AccountKeys.loginSecret("a@b.co", "long password"))
    }
}
