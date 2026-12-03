package kr.co.synapseai.entrust.core

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * 웹 검표 코드(live-core.js)와의 호환 시험용 자료.
 * ENTRUST_VECTORS_OUT 이 있으면 안드로이드 core 가 만든 QR 들을 파일로 쓰고(→ node 가 웹 코드로 검사),
 * ENTRUST_WEB_ET1 이 있으면 웹이 만든 예매처 표(ET1)를 안드로이드 core 로 연다.
 */
class WebVectorsTest {
    @Test fun writeVectors() {
        val out = System.getenv("ENTRUST_VECTORS_OUT") ?: return
        val shop = EcP256.SoftSigner(EcP256.generate())
        val device = EcP256.SoftSigner(EcP256.generate())
        val now = Entrust.now()
        val t = Terms("tk_" + Entrust.randomB64(16), "T24-0001", "체험 공연 · ENTRUST 시연", "서울보증보험 본사", "A-3,A-4", "1", 2,
            37.5714, 127.0017, 200.0, now - 60, now + 3600, Entrust.shopId(shop.publicRaw65))
        val et1 = Entrust.signTicket(t, shop)
        val tk = Entrust.openTicket(et1)
        val el2 = Entrust.lockQr(tk, device.publicRaw65)
        val eq2 = EntrySession.open(t.ck, device, now - 2).entryQr(t.ck, now)
        val gateSigner = EcP256.SoftSigner(EcP256.generate())
        val issuer = GateChallenges("1", gateSigner)
        val eg1 = issuer.issue(now)
        val gatePk = B64U.encode(gateSigner.publicRaw65)
        val challenge = checkNotNull(GateChallenge.verify(eg1, "1", gatePk, now))
        val pending = EntrySession.begin(t.ck, now, challenge.id)
        val eq3 = pending.finish(device.signDer(pending.message)).entryQr(t.ck, now)
        val reg = checkNotNull(Gate.parseShopQr(Entrust.shopQr("티켓24", shop.publicRaw65)))
        val lock = (Gate.readLockQr(el2, mapOf(reg.id to reg), emptyMap()) as GateResult.Ok).value
        val locks = mapOf(t.ck to lock)
        assertEquals(GateResult.Fail(GateCode.CHALLENGE_REQUIRED), Gate.verifyEntry(eq2, locks, emptyMap(), gate = "1", now = now, allowLegacy = false))
        assertTrue(Gate.verifyEntry(eq3, locks, emptyMap(), gate = "1", now = now, consumeChallenge = issuer::consume) is GateResult.Ok)
        assertEquals(GateResult.Fail(GateCode.BAD_CHALLENGE), Gate.verifyEntry(eq3, locks, emptyMap(), gate = "1", now = now, consumeChallenge = issuer::consume))
        val recordTerms = buildJsonObject { put("ck", t.ck); put("qty", 2) }
        val entry = ManifestEntry("fixture-ticket-001", recordTerms, 1, null, false, "paper", 0, null)
        val manifest = GateManifest("fixture-tenant", "fixture-show", "1", now, now + 60, now + 60, listOf(entry))
        val record = GateRecord.signed(manifest, entry, now, 1, null) { EcP256.derToRaw(gateSigner.signDer(it)) }
        val o = buildJsonObject {
            put("record", opsJson.encodeToJsonElement(GateRecord.serializer(), record))
            put("recordKey", B64U.encode(gateSigner.pair.public.encoded))
            put("eg1", eg1); put("gatePk", gatePk); put("eq3", eq3)
            put("now", now); put("ck", t.ck); put("es1", Entrust.shopQr("티켓24", shop.publicRaw65)); put("et1", et1); put("el2", el2); put("eq2", eq2)
            put("ec1", Entrust.cancelNotice(t.ck, shop)); put("shopPk", B64U.encode(shop.publicRaw65))
        }
        File(out).writeText(o.toString())
    }

    @Test fun openWebTicket() {
        val et1 = System.getenv("ENTRUST_WEB_ET1") ?: return
        val tk = Entrust.openTicket(et1)
        val reg = Gate.parseShopQr(Entrust.shopQr("웹 예매처", B64U.decode(tk.k)!!))!!
        assertEquals(reg.id, tk.terms.shop)
        val device = EcP256.SoftSigner(EcP256.generate())
        val r = Gate.readLockQr(Entrust.lockQr(tk, device.publicRaw65), mapOf(reg.id to reg), emptyMap())
        assertTrue(r is GateResult.Ok, "$r")
        println("WEB_ET1_OK ${tk.terms.ck}")
    }

    @Test fun openWebEntry() {
        val path = System.getenv("ENTRUST_WEB_EQ3") ?: return
        val v = json.parseToJsonElement(File(path).readText()).jsonObject
        fun field(key: String) = v.getValue(key).jsonPrimitive.content
        val now = field("now").toLong()
        val challenge = checkNotNull(GateChallenge.verify(field("eg1"), "2", field("gatePk"), now))
        val shop = checkNotNull(Gate.parseShopQr(field("es1")))
        val lock = (Gate.readLockQr(field("el2"), mapOf(shop.id to shop), emptyMap()) as GateResult.Ok).value
        val result = Gate.verifyEntry(field("eq3"), mapOf(lock.terms.ck to lock), emptyMap(), gate = "2", now = now,
            allowLegacy = false, consumeChallenge = { gate, id, at -> gate == challenge.gate && id == challenge.id && at == challenge.issued })
        assertTrue(result is GateResult.Ok, "$result")
        println("WEB_EQ3_OK")
    }

    @Test fun openWebManifest() {
        val path = System.getenv("ENTRUST_WEB_EQ3") ?: return
        val vectors = opsJson.parseToJsonElement(File(path).readText()).jsonObject
        val envelope = opsJson.decodeFromJsonElement<ManifestEnvelope>(vectors.getValue("manifestEnvelope"))
        val config = GateConfig("", "fixture-tenant", "fixture-show", "", vectors.getValue("manifestKey").jsonPrimitive.content)
        val manifest = envelope.open(config, "1")
        assertTrue(manifest.valid(manifest.issuedAt))
        assertEquals(false, manifest.valid(manifest.expiresAt + 1))
        assertFails { envelope.open(config, "2") }
        assertFails { envelope.copy(manifest = envelope.manifest + " ").open(config, "1") }
        val entry = manifest.entries.single()
        assertTrue(entry.cancelled)
        val record = GateRecord.signed(manifest, entry, manifest.issuedAt, 1, null) { ByteArray(64) }
        val pending = GateQueue(envelope, listOf(record))
        assertEquals(2, pending.used(entry))
        val acknowledged = pending.acknowledge(entry, "pass", 2)
        assertTrue(acknowledged.records.isEmpty())
        assertEquals(2, acknowledged.used(entry))
        assertEquals(3, pending.acknowledge(entry, "conflict", null).used(entry))
        println("WEB_MANIFEST_OK")
    }

}
