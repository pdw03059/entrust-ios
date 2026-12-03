package kr.co.synapseai.entrust.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.UUID

@Serializable
data class GateConfig(val endpoint: String, val tenant: String, val show: String, val token: String, val signer: String, val gate: String = "1")

@Serializable
data class ManifestEnvelope(val manifest: String, val signature: String) {
    fun open(config: GateConfig, gate: String): GateManifest {
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(requireNotNull(B64U.decode(config.signer))))
        require(Signature.getInstance("Ed25519").run {
            initVerify(key)
            update(("ENTRUST-manifest|v1|" + manifest).toByteArray())
            verify(requireNotNull(B64U.decode(signature)))
        })
        return opsJson.decodeFromString<GateManifest>(manifest).also {
            require(it.tenant == config.tenant && it.show == config.show && it.gate == gate)
            require(it.expiresAt <= it.showEndsAt && it.entries.map { entry -> entry.ticket }.distinct().size == it.entries.size)
        }
    }
}

@Serializable
data class GateManifest(val tenant: String, val show: String, val gate: String, val issuedAt: Long,
    val expiresAt: Long, val showEndsAt: Long, val entries: List<ManifestEntry>) {
    fun valid(now: Long) = now <= expiresAt && now >= issuedAt - 5
}

@Serializable
data class ProofOrigin(val org: String, val rp: String)

@Serializable
data class ManifestEntry(val ticket: String, val terms: JsonObject, val keyVersion: Int, val pk: String?,
    val cancelled: Boolean, val channel: String, val used: Int, val deviceProof: ProofOrigin?) {
    val ck get() = terms.getValue("ck").jsonPrimitive.content
    val qty get() = terms.getValue("qty").jsonPrimitive.int
    fun lock(): GateLock? {
        if (channel != "entrust" || pk == null || deviceProof == null) return null
        return GateLock(opsJson.decodeFromJsonElement<Terms>(terms), pk, deviceProof.rp, deviceProof.org, "")
    }
}

@Serializable
data class GateRecord(val show: String, val ticket: String, val requestKey: String, val gate: String,
    val kind: String, val keyVersion: Int, val scannedAt: Long, val sig: String,
    val count: Int? = null, val reason: String? = null) {
    companion object {
        fun signed(manifest: GateManifest, entry: ManifestEntry, at: Long, count: Int, reason: String?,
            sign: (ByteArray) -> ByteArray): GateRecord {
            val id = UUID.randomUUID().toString()
            val kind = if (reason == null) "pass" else "reject"
            val input = JsonArray(listOf("ENTRUST-gate-record-v1", manifest.tenant, manifest.show, entry.ticket,
                id, manifest.gate, kind).map(::JsonPrimitive) +
                listOf(reason?.let(::JsonPrimitive) ?: JsonPrimitive(count), JsonPrimitive(entry.keyVersion), JsonPrimitive(at)))
            return GateRecord(manifest.show, entry.ticket, id, manifest.gate, kind, entry.keyVersion, at,
                B64U.encode(sign(input.toString().toByteArray())), count.takeIf { reason == null }, reason)
        }
    }
}

@Serializable
data class GateQueue(val envelope: ManifestEnvelope? = null, val records: List<GateRecord> = emptyList(),
    val consumed: Map<String, Int> = emptyMap()) {
    fun used(entry: ManifestEntry): Int = maxOf(entry.used, consumed[entry.ticket] ?: 0) +
        records.filter { it.ticket == entry.ticket && it.kind == "pass" }.sumOf { it.count ?: 0 }

    fun acknowledge(entry: ManifestEntry, kind: String, serverUsed: Int?): GateQueue {
        val total = when (kind) {
            "pass" -> maxOf(entry.used, consumed[entry.ticket] ?: 0, requireNotNull(serverUsed))
            "conflict" -> entry.qty
            "reject" -> consumed[entry.ticket] ?: 0
            else -> error("Invalid acknowledgement")
        }
        return copy(records = records.drop(1), consumed = consumed + (entry.ticket to total))
    }
}

val opsJson = Json { ignoreUnknownKeys = true }
