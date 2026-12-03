package kr.co.synapseai.entrust.admin

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import kr.co.synapseai.entrust.core.*
import java.net.URI
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.HttpsURLConnection
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class ServerGate(context: Context) {
    private val disk = context.getSharedPreferences("entrust.gate.server", Context.MODE_PRIVATE)
    private val alias = "entrust-gate-record"
    private val loadedConfig = runCatching {
        disk.getString("config", null)?.let {
            opsJson.decodeFromString<GateConfig>(decrypt(requireNotNull(B64U.decode(it))).decodeToString())
        }
    }
    private val loadedQueue = runCatching {
        disk.getString("queue", null)?.let { opsJson.decodeFromString<GateQueue>(it) } ?: GateQueue()
    }
    val storageAvailable = loadedConfig.isSuccess && loadedQueue.isSuccess
    var config: GateConfig? = loadedConfig.getOrNull()
        private set
    var queue = loadedQueue.getOrNull() ?: GateQueue()
        private set

    private fun storageKey(): SecretKey {
        val name = "entrust-gate-settings"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(name, null)
        if (existing is SecretKey) return existing
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun encrypt(value: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, storageKey())
        iv + doFinal(value)
    }

    private fun decrypt(value: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, storageKey(), GCMParameterSpec(128, value.copyOfRange(0, 12)))
        doFinal(value, 12, value.size - 12)
    }

    fun configure(value: GateConfig?) {
        if (value == config) return
        check(storageAvailable)
        val sameScope = value != null && config?.copy(token = value.token) == value
        require(sameScope || queue.records.isEmpty())
        if (value != null) {
            val url = URI(value.endpoint)
            require(url.scheme == "https" && url.host != null && url.userInfo == null && url.fragment == null && url.query == null)
            require(listOf(value.tenant, value.show).all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) })
            require(value.gate.matches(Regex("[A-Za-z0-9-]{1,16}")))
            require(value.token.matches(Regex("[A-Za-z0-9_-]{43}")) && B64U.decode(value.signer)?.size == 44)
            java.security.KeyFactory.getInstance("Ed25519")
        }
        val encoded = value?.let { B64U.encode(encrypt(opsJson.encodeToString(it).toByteArray())) }
        val transaction = disk.edit().putString("config", encoded)
        if (!sameScope) transaction.remove("queue")
        check(transaction.commit())
        config = value
        if (!sameScope) queue = GateQueue()
    }

    fun save(next: GateQueue) {
        check(disk.edit().putString("queue", opsJson.encodeToString(next)).commit())
        queue = next
    }

    private fun key(): KeyStore.PrivateKeyEntry {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256).build())
            }.generateKeyPair()
        }
        return store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
    }

    fun signingKey(): String = B64U.encode(key().certificate.publicKey.encoded)
    fun sign(bytes: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(key().privateKey)
        update(bytes)
        EcP256.derToRaw(sign())
    }

    class Rejected : Exception()

    suspend fun request(action: String, fields: JsonObject): JsonObject {
        val active = requireNotNull(config)
        return withContext(Dispatchers.IO) {
            val connection = URI(active.endpoint).toURL().openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                connection.doOutput = true
                connection.setRequestProperty("Authorization", "Bearer ${active.token}")
                connection.setRequestProperty("Content-Type", "application/json")
                val body = JsonObject(fields + ("action" to JsonPrimitive(action))).toString().toByteArray()
                connection.outputStream.use { it.write(body) }
                if (connection.responseCode !in 200..299) throw Rejected()
                val answer = connection.inputStream.use { input ->
                    val bytes = input.readNBytes(8_000_001)
                    if (bytes.size > 8_000_000) throw Rejected()
                    runCatching { opsJson.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
                } ?: throw Rejected()
                if (answer["ok"]?.jsonPrimitive?.booleanOrNull != true) throw Rejected()
                answer
            } finally {
                connection.disconnect()
            }
        }
    }
}
