package kr.co.synapseai.entrust.entrust

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kr.co.synapseai.entrust.core.B64U
import kr.co.synapseai.entrust.core.EcP256
import kr.co.synapseai.entrust.core.Entrust
import kr.co.synapseai.entrust.ui.DeviceKey
import java.net.HttpURLConnection
import java.net.URL

@Serializable
internal data class Registration(
    val tenant: String, val show: String, val ticket: String, val ck: String,
    val nonce: String, val keyVersion: Int, val until: Long, val permit: String, val playProject: Long? = null, val appAttest: Boolean? = null,
) {
    companion object {
        private val id = Regex("[A-Za-z0-9_-]{1,64}")
        fun parse(qr: String, expectedTicket: String): Registration? {
            if (!qr.startsWith("ER1.") || qr.length > 2000) return null
            return runCatching {
                val raw = checkNotNull(B64U.decode(qr.drop(4)))
                Json.decodeFromString(serializer(), String(raw, Charsets.UTF_8))
            }.getOrNull()?.takeIf { value ->
                listOf(value.tenant, value.show, value.ticket).all(id::matches) && value.ck == expectedTicket &&
                    Entrust.now() <= value.until && value.keyVersion > 0 &&
                    B64U.decode(value.nonce)?.size == 32
            }
        }
    }

    fun prepare(context: Context): PreparedRegistration {
        val nonceBytes = checkNotNull(B64U.decode(nonce))
        val rawKey = DeviceKey.create(context, nonceBytes)
        val pk = B64U.encode(Entrust.spki(rawKey))
        val binding = """["ENTRUST-registration-v1","$tenant","$show","$ck",$keyVersion,"$nonce","$pk"]""".toByteArray(Charsets.UTF_8)
        return PreparedRegistration(pk, binding, DeviceKey.attestationChain())
    }
}

@Serializable
private data class RegistrationRequest(
    val action: String = "ticket.register", val platform: String = "android",
    val tenant: String, val show: String, val ticket: String, val nonce: String, val keyVersion: Int, val until: Long, val permit: String,
    val requestKey: String, val pk: String, val sig: String, val chain: List<String>, val playToken: String?,
)

internal data class PreparedRegistration(val pk: String, val binding: ByteArray, val chain: List<String>) {
    fun send(reg: Registration, sig: ByteArray, playToken: String?): Boolean {
        val body = RegistrationRequest(tenant = reg.tenant, show = reg.show, ticket = reg.ticket, nonce = reg.nonce,
            keyVersion = reg.keyVersion, until = reg.until, permit = reg.permit, requestKey = B64U.encode(EcP256.sha256(binding)), pk = pk,
            sig = B64U.encode(EcP256.derToRaw(sig)), chain = chain, playToken = playToken)
        val endpoint = URL("https://${Entrust.RP}/_fn/operations")
        val connection = endpoint.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = Json { encodeDefaults = true }.encodeToString(RegistrationRequest.serializer(), body).toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            return connection.responseCode == 200 && connection.inputStream.use { input ->
                val bytes = ByteArray(1024)
                var length = 0
                while (length < bytes.size) {
                    val read = input.read(bytes, length, bytes.size - length)
                    if (read < 0) break
                    length += read
                }
                val response = Json.parseToJsonElement(String(bytes, 0, length, Charsets.UTF_8))
                (response as? kotlinx.serialization.json.JsonObject)?.get("registered")?.toString() == "true"
            }
        } finally {
            connection.disconnect()
        }
    }
}
