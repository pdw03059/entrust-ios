// ENTRUST 안드로이드 앱(관객) 상태: 티켓24에서 산 표 받기 → 키스토어 열쇠로 지문 잠금 → 검표기(관리자 앱) 등록
// → 공연장 반경 안 · 입장 시간 안에서만 10초마다 바뀌는 입장 QR. (아이폰 Sources/EntrustApp.swift 의 AppModel 과 같은 흐름)
package kr.co.synapseai.entrust.entrust

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import kotlinx.serialization.json.Json
import kr.co.synapseai.entrust.core.Entrust
import kr.co.synapseai.entrust.core.EcP256
import kr.co.synapseai.entrust.core.B64U
import kr.co.synapseai.entrust.core.EntrustException
import kr.co.synapseai.entrust.core.EntrySession
import kr.co.synapseai.entrust.core.GateChallenge
import kr.co.synapseai.entrust.core.StoredTicket
import kr.co.synapseai.entrust.ui.DeviceKey
import kr.co.synapseai.entrust.ui.DeviceKeyException
import kr.co.synapseai.entrust.ui.Prefs
import kr.co.synapseai.entrust.ui.dur

private val storeJson = Json { ignoreUnknownKeys = true }

data class TimeState(val ok: Boolean, val text: String)

class AppModel(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext, "entrust")
    private val main = Handler(Looper.getMainLooper())

    var ticket by mutableStateOf<StoredTicket?>(null)
    var notice by mutableStateOf("")
    var busy by mutableStateOf(false)
    var lockText by mutableStateOf<String?>(null)
        private set
    var entryText by mutableStateOf<String?>(null)
        private set
    var qrLeft by mutableIntStateOf(Entrust.ENTRY_TTL)
        private set
    var bioLeft by mutableIntStateOf(Entrust.BIO_TTL)
        private set
    var now by mutableLongStateOf(Entrust.now())
        private set
    var session by mutableStateOf<EntrySession?>(null)
        private set
    private var lastQrAt = 0L

    init {
        ticket = prefs.get(STORE_KEY)?.let { runCatching { storeJson.decodeFromString(StoredTicket.serializer(), it) }.getOrNull() }
        val t = ticket
        if (t != null && t.locked && !DeviceKey.exists) {
            ticket = t.copy(locked = false, registered = false)
        }
    }

    private fun save() {
        val t = ticket
        prefs.put(STORE_KEY, t?.let { storeJson.encodeToString(StoredTicket.serializer(), it) })
    }

    /* 1. 예매처 표 받기 */
    fun receive(text: String) {
        if (busy) return
        notice = ""
        try {
            val t = Entrust.openTicket(text)
            val cur = ticket
            if (cur != null && cur.terms.ck == t.terms.ck && cur.locked) {
                notice = "이미 받아서 잠근 표예요."
                return
            }
            closeQr()
            DeviceKey.delete()
            lockText = null
            ticket = t
            save()
        } catch (e: EntrustException) {
            notice = if (e.code == "badShopSig") "예매처 서명이 맞지 않아요(표 내용이 바뀌었어요)."
            else "예매처 표 코드를 읽을 수 없어요. 티켓24에서 다시 보내 주세요."
        } catch (e: Exception) {
            notice = "예매처 표 코드를 읽을 수 없어요. 티켓24에서 다시 보내 주세요."
        }
    }

    fun receiveURL(url: String) {
        val t = Entrust.urlParam(url, "t")
        if (!t.isNullOrEmpty()) receive(t)
    }

    /* 2. 키스토어 열쇠로 잠그기: 열쇠를 만들고 지문으로 한 번 서명해 봐서 실제로 쓸 수 있는지 확인 */
    fun lock(activity: FragmentActivity) {
        if (ticket == null || busy) return
        notice = ""
        DeviceKey.biometricProblem(activity)?.let { notice = it; return }
        busy = true
        Thread {
            val pub = try {
                DeviceKey.create(appContext)
            } catch (e: Exception) {
                DeviceKey.delete()
                val msg = describe(e)
                main.post { notice = msg; busy = false }
                return@Thread
            }
            main.post {
                DeviceKey.sign(activity, "ENTRUST-lock-check".toByteArray(Charsets.UTF_8), "표를 이 폰에 잠글게요", "지문을 확인해 주세요") { r ->
                    r.fold(
                        onSuccess = { finishLock(pub) },
                        onFailure = { e ->
                            DeviceKey.delete()
                            notice = describe(e)
                            busy = false
                        },
                    )
                }
            }
        }.start()
    }

    fun registerOnline(activity: FragmentActivity, text: String) {
        val current = ticket ?: return
        if (busy) return
        val reg = Registration.parse(text, current.terms.ck)
        if (reg == null) { notice = "직원에게 이 표의 기기 등록 QR을 다시 요청해 주세요."; return }
        closeQr()
        gateChallenge = null
        busy = true
        notice = "이 기기를 등록하고 있어요."
        ticket = current.copy(locked = false, registered = false)
        save()
        fun failed() {
            busy = false
            notice = "기기 등록을 마치지 못했어요. 연결 상태를 확인한 뒤 직원에게 다시 요청해 주세요."
        }
        Thread {
            val prepared = runCatching { reg.prepare(appContext) }.getOrNull()
            main.post {
                if (prepared == null) { failed(); return@post }
                DeviceKey.sign(activity, prepared.binding, "기기 등록", "표를 이 기기에 등록하려면 지문을 확인해 주세요") { approval ->
                    val sig = approval.getOrNull()
                    if (sig == null) { failed(); return@sign }
                    val hash = B64U.encode(EcP256.sha256(prepared.binding))
                    PlayIntegrity(appContext, reg.playProject).request(hash) { token ->
                        if (token.isFailure) { failed(); return@request }
                        Thread {
                            val accepted = runCatching { prepared.send(reg, sig, token.getOrNull()) }
                                .recoverCatching { prepared.send(reg, sig, token.getOrNull()) }.getOrDefault(false)
                            main.post {
                                if (!accepted) { failed(); return@post }
                                ticket = current.copy(locked = true, registered = true)
                                save()
                                busy = false
                                notice = "기기 등록을 마쳤어요. 입구에서 QR을 읽어 주세요."
                            }
                        }.start()
                    }
                }
            }
        }.start()
    }

    private fun finishLock(pub: ByteArray) {
        busy = false
        val t = ticket?.copy(locked = true) ?: return
        ticket = t
        save()
        setLockQr(t, pub)
    }

    private fun setLockQr(t: StoredTicket, pub: ByteArray) {
        lockText = Entrust.lockQr(t, pub)
    }

    /* 3. 검표기 등록 */
    fun refreshLockQr() {
        val t = ticket ?: return
        if (!t.locked || lockText != null) return
        val pub = runCatching { DeviceKey.publicKey() }.getOrNull() ?: return
        setLockQr(t, pub)
    }

    val adminURL: String?
        get() = lockText?.let { "entrustadmin://lock#l=" + Entrust.urlValue(it) }

    fun markRegistered() {
        val t = ticket?.copy(registered = true) ?: return
        ticket = t
        save()
    }

    /* 4. 입장 QR */
    fun timeState(): TimeState {
        val t = ticket?.terms ?: return TimeState(false, "")
        if (now < t.from) return TimeState(false, "${dur(t.from - now)} 뒤 열림")
        if (now > t.to) return TimeState(false, "끝났어요")
        return TimeState(true, "열림 · ${dur(t.to - now)} 남음")
    }

    private var gateChallenge: GateChallenge? = null
    private var gateTtl = Entrust.ENTRY_TTL

    fun readGateChallenge(text: String): Boolean {
        val gate = ticket?.terms?.gate ?: return false
        val parts = text.split('~', limit = 4)
        val ttl = parts.getOrNull(2)?.toIntOrNull()
        val challenge = if (parts.size == 3 && ttl != null) {
            GateChallenge.verify(parts[0], gate, parts[1], Entrust.now(), ttl)
        } else null
        if (challenge == null || ttl == null) {
            notice = "담당 입구의 새 QR을 다시 읽어 주세요."
            return false
        }
        closeQr()
        gateChallenge = challenge
        gateTtl = ttl
        notice = "입구 QR을 읽었어요. 바로 지문을 확인해 주세요."
        return true
    }

    fun openQr(activity: FragmentActivity, placeOK: Boolean) {
        val t = ticket ?: return
        if (!placeOK || !timeState().ok || busy) return
        val challenge = gateChallenge
        if (challenge != null && Entrust.now() - challenge.issued > gateTtl) {
            notice = "입구 QR이 만료됐어요. 새 입구 QR을 읽어 주세요."
            return
        }
        notice = ""
        busy = true
        val pending = try {
            EntrySession.begin(t.terms.ck, challengeId = challenge?.id)
        } catch (e: Exception) {
            notice = describe(e); busy = false; return
        }
        DeviceKey.sign(activity, pending.message, "입장 QR 열기", "입장 QR을 열려면 지문을 확인해 주세요") { r ->
            r.fold(
                onSuccess = { sig ->
                    busy = false
                    if (ticket?.terms?.ck != t.terms.ck || gateChallenge !== challenge) return@fold
                    session = pending.finish(sig)
                    tick(placeOK = true, force = true)
                },
                onFailure = { e ->
                    notice = describe(e)
                    busy = false
                },
            )
        }
    }

    fun tick(placeOK: Boolean, force: Boolean = false) {
        now = Entrust.now()
        val t = ticket ?: return
        val s = session ?: return
        val bl = Entrust.BIO_TTL - (now - s.bts)
        if (bl <= 0) { closeQr(); return } // 30초가 지나면 다시 지문 확인
        if (!timeState().ok) { closeQr("입장 시간이 끝나 QR을 닫았어요."); return }
        if (!placeOK) { closeQr("공연장 반경을 벗어나 QR을 닫았어요."); return }
        val challenge = gateChallenge
        if (challenge != null && now - challenge.issued > gateTtl) {
            closeQr("입구 QR이 만료됐어요. 새 입구 QR을 읽어 주세요.")
            return
        }
        if (force || (challenge == null && now - lastQrAt >= Entrust.ENTRY_TTL)) {
            lastQrAt = now
            runCatching { s.entryQr(t.terms.ck, now) }.getOrNull()?.let { entryText = it }
        }
        qrLeft = if (challenge == null) (Entrust.ENTRY_TTL - (now - lastQrAt)).toInt()
        else (gateTtl - (now - challenge.issued)).coerceIn(0, gateTtl.toLong()).toInt()
        bioLeft = bl.toInt()
    }

    fun closeQr(msg: String = "") {
        session = null
        entryText = null
        if (msg.isNotEmpty()) notice = msg
    }

    fun reset() {
        if (busy) return
        closeQr()
        gateChallenge = null
        DeviceKey.delete()
        ticket = null
        lockText = null
        notice = ""
        save()
    }

    companion object {
        private const val STORE_KEY = "entrust.ticket.v1"

        fun describe(e: Throwable): String {
            val m = e.message
            if (e is DeviceKeyException && m == "취소") return "취소했어요. 다시 눌러 주세요."
            if (!m.isNullOrBlank() && (e is DeviceKeyException)) return m
            return "지문 확인 · 열쇠 사용에 실패했어요. 지문을 새로 등록했다면 표를 다시 받아 주세요."
        }
    }
}
