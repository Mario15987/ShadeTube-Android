package app.shadetube.android.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureStore(context: Context) {
    private val file = File(context.filesDir, "secure_store.json")
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class CipherEntry(val iv: String, val data: String)

    fun putSecret(key: String, value: String) = synchronized(lock) {
        val entries = loadMap().toMutableMap()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        entries[key] = CipherEntry(
            iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
            data = Base64.encodeToString(encrypted, Base64.NO_WRAP),
        )
        saveMap(entries)
    }

    fun getSecret(key: String): String? = synchronized(lock) {
        val entry = loadMap()[key] ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(128, Base64.decode(entry.iv, Base64.NO_WRAP))
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), spec)
            String(cipher.doFinal(Base64.decode(entry.data, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull()
    }

    fun removeSecret(key: String) = synchronized(lock) {
        val entries = loadMap().toMutableMap()
        if (entries.remove(key) != null) {
            saveMap(entries)
        }
    }

    private fun loadMap(): Map<String, CipherEntry> {
        if (!file.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, CipherEntry>>(file.readText())
        }.getOrDefault(emptyMap())
    }

    private fun saveMap(map: Map<String, CipherEntry>) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(map))
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        keyGen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return keyGen.generateKey()
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "shadetube_master_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
