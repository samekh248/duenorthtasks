package app.duenorth.tasks.provider.todoist.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.duenorth.tasks.provider.todoist.api.todoistJson
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps Todoist's tokens in private preferences, encrypted with an AES key that never leaves the
 * Android Keystore. Todoist has no sign-in library with a token store of its own, so this is the
 * platform-managed store the constitution asks for. Anything unreadable counts as signed out.
 */
internal class KeystoreTokenStore(context: Context) : TokenStore {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun load(): StoredTokens? = runCatching {
        val sealed = prefs.getString(KEY_TOKENS, null) ?: return null
        val bytes = Base64.decode(sealed, Base64.NO_WRAP)
        val iv = bytes.copyOfRange(0, IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
        todoistJson.decodeFromString(StoredTokens.serializer(), plain.decodeToString())
    }.getOrNull()

    override fun save(tokens: StoredTokens?) {
        if (tokens == null) {
            prefs.edit().remove(KEY_TOKENS).apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed =
            cipher.iv +
                cipher.doFinal(todoistJson.encodeToString(StoredTokens.serializer(), tokens).encodeToByteArray())
        // commit, not apply: a rotated refresh token must be on disk before the old one is forgotten.
        prefs.edit().putString(KEY_TOKENS, Base64.encodeToString(sealed, Base64.NO_WRAP)).commit()
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS = "todoist_account"
        const val KEY_TOKENS = "tokens"
        const val KEY_ALIAS = "due_north_todoist_tokens"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
