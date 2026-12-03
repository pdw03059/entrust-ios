package kr.co.synapseai.entrust.core

data class GateChallenge(val id: String, val gate: String, val issued: Long) {
    companion object {
        fun verify(token: String, gate: String, publicKey: String, now: Long, ttl: Int = Entrust.ENTRY_TTL): GateChallenge? {
            if (token.length > 180 || now !in 0..0xffffffffL || ttl !in listOf(5, Entrust.ENTRY_TTL)) return null
            val parts = token.split('.')
            if (parts.size != 5 || parts[0] != "EG1" || parts[1] != B64U.encode(gate.toByteArray(Charsets.UTF_8))) return null
            val issued = parts[2].toLongOrNull() ?: return null
            if (issued.toString() != parts[2] || issued !in 0..0xffffffffL ||
                issued > now + Gate.FUTURE_SKEW || now - issued > ttl) return null
            val nonce = B64U.decode(parts[3]) ?: return null
            val signature = B64U.decode(parts[4]) ?: return null
            val key = B64U.decode(publicKey) ?: return null
            if (nonce.size != 16 || signature.size != 64 || B64U.encode(nonce) != parts[3] ||
                B64U.encode(signature) != parts[4]) return null
            val input = challengeInput(parts.slice(1..3).joinToString("."))
            if (!EcP256.verifyRaw(key, signature, input)) return null
            return GateChallenge(B64U.encode(EcP256.sha256(input)), gate, issued)
        }
    }
}

private fun challengeInput(payload: String) = "ENTRUST-gate|v1|$payload".toByteArray(Charsets.UTF_8)

class GateChallenges(private val gate: String, private val signer: Signer, private val ttl: Int = Entrust.ENTRY_TTL) {
    private val gateBytes = gate.toByteArray(Charsets.UTF_8)
    private val outstanding = mutableMapOf<String, Long>()

    init {
        require(gateBytes.size in 1..32 && ttl in listOf(5, Entrust.ENTRY_TTL))
    }

    @Synchronized
    fun issue(now: Long = Entrust.now()): String {
        require(now in 0..0xffffffffL)
        outstanding.entries.removeAll { now - it.value > ttl }
        val payload = "${B64U.encode(gateBytes)}.$now.${Entrust.randomB64(16)}"
        val input = challengeInput(payload)
        val signature = EcP256.derToRaw(signer.signDer(input))
        outstanding[B64U.encode(EcP256.sha256(input))] = now
        return "EG1.$payload.${B64U.encode(signature)}"
    }

    @Synchronized
    fun consume(gate: String, id: String, now: Long): Boolean {
        val issued = outstanding[id] ?: return false
        if (this.gate != gate || now !in 0..0xffffffffL || now - issued !in 0..ttl.toLong()) return false
        return outstanding.remove(id) != null
    }
}
