// 검표: 담당 입구 · 판정 큰 글씨 · 카메라 · 숫자 · 최근 기록 10줄
package kr.co.synapseai.entrust.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.selection.SelectionContainer
import kr.co.synapseai.entrust.core.GateConfig
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import kr.co.synapseai.entrust.ui.QRView
import kr.co.synapseai.entrust.ui.BroadcastGateQr
import kr.co.synapseai.entrust.ui.GateBluetoothPermissionButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.co.synapseai.entrust.ui.Palette
import kr.co.synapseai.entrust.ui.QRScanner
import kr.co.synapseai.entrust.ui.clockSec

private val warnYellow = Color(0xFFF0A34A) // 아이폰 Color(red: 0.94, green: 0.64, blue: 0.29)

@Composable
fun GateScreen(store: AdminStore) {
    // 화면에 들어올 때마다 켜짐(아이폰 onAppear/onDisappear)
    var scanning by remember { mutableStateOf(true) }

    val serverMode = store.serverConfig != null
    LaunchedEffect(serverMode) {
        while (serverMode) {
            store.refreshServer()
            delay(30_000)
        }
    }
    var bluetooth by remember { mutableStateOf(false) }
    var challengeQr by remember(store.activeGate, store.pilot, store.ttl, serverMode) { mutableStateOf<String?>(null) }
    LaunchedEffect(store.activeGate, store.pilot, store.ttl, serverMode) {
        while (store.pilot || serverMode) {
            challengeQr = store.issueChallenge()
            delay(3000)
        }
    }

    BroadcastGateQr(challengeQr, (store.pilot || serverMode) && bluetooth)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenTitle("검표")
        ServerSettings(store)
        if (!serverMode) Segmented(listOf("1", "2", "3"), store.gate, { "${it}번 입구" }) { store.updateGate(it) }
        else {
            Text("${store.activeGate}번 입구")
            Segmented(listOf("1", "2", "3"), store.scanCount.toString(), { "${it}명" }) { store.scanCount = it.toInt() }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(store.pilot, { store.configureEntry(it, store.ttl) })
            Text("시범 공연 모드 (입구 QR 필수)")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(store.ttl == 5, { store.configureEntry(store.pilot, if (it) 5 else 10) })
            Text("유효 시간 5초")
        }
        if (store.pilot || serverMode) {
            GateBluetoothPermissionButton(advertise = true, active = bluetooth) { bluetooth = it }
            challengeQr?.let { QRView(it) }
            Text(if (challengeQr == null) "입구 QR을 표시할 수 없어요." else "관객에게 입구 QR을 먼저 보여 주세요.")
        }

        store.verdict?.let { v ->
            val bg = when (v.kind) { 0 -> Palette.okGreen; 1 -> Palette.badRed; else -> warnYellow }
            val fg = if (v.kind == 2) Palette.ink else Color.White
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(bg)
                    .clickable { store.verdict = null }
                    .padding(vertical = 22.dp, horizontal = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(v.title, fontSize = 38.sp, fontWeight = FontWeight.ExtraBold, color = fg, textAlign = TextAlign.Center, lineHeight = 44.sp)
                Text(v.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = fg, textAlign = TextAlign.Center)
            }
        }

        if (scanning) {
            Box(Modifier.fillMaxWidth().height(340.dp).clip(RoundedCornerShape(20.dp))) {
                QRScanner(Modifier.fillMaxSize(), active = true) { store.handle(it) }
                Box(Modifier.fillMaxSize().padding(70.dp).border(3.dp, Color.White.copy(alpha = 0.8f), RoundedCornerShape(14.dp)))
            }
        }
        TextButton(onClick = { scanning = !scanning }) {
            Text(if (scanning) "카메라 끄기" else "카메라 켜기", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }

        if (!serverMode) Row(Modifier.fillMaxWidth()) {
            Stat("예매처", store.shops.size, Modifier.weight(1f))
            Stat("등록된 표", store.locks.size, Modifier.weight(1f))
            Stat("입장", store.entered.size, Modifier.weight(1f))
            Stat("취소", store.cancelled.size, Modifier.weight(1f))
        }
        if (!serverMode) Text(
            "읽는 것: 예매처 등록(티켓24 '연동') · 표 등록(ENTRUST) · 입장 QR · 취소 알림. 같은 폰의 앱에서 넘긴 것도 여기서 판정해요.",
            fontSize = 13.sp, color = Palette.muted,
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            store.log.takeLast(10).reversed().forEach { l ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(clockSec(l.at), fontSize = 12.sp, color = Palette.muted, style = tnum)
                    Text(l.text, fontSize = 12.sp, color = if (l.ok) Palette.ink else Palette.badRed, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Stat(k: String, n: Int, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("$n", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, style = tnum)
        Text(k, fontSize = 12.sp, color = Palette.muted)
    }
}

@Composable
private fun ServerSettings(store: AdminStore) {
    var expanded by remember { mutableStateOf(false) }
    val config = store.serverConfig
    var endpoint by remember(config) { mutableStateOf(config?.endpoint.orEmpty()) }
    var tenant by remember(config) { mutableStateOf(config?.tenant.orEmpty()) }
    var show by remember(config) { mutableStateOf(config?.show.orEmpty()) }
    var token by remember(config) { mutableStateOf(config?.token.orEmpty()) }
    var gate by remember(config) { mutableStateOf(config?.gate ?: store.gate) }
    var signer by remember(config) { mutableStateOf(config?.signer.orEmpty()) }
    Text(if (config == null) "단독 검표" else "서버 검표")
    if (store.serverStatus.isNotEmpty()) Text(store.serverStatus)
    TextButton(onClick = { expanded = !expanded }) { Text("서버 설정") }
    if (config != null) TextButton(onClick = store::refreshServer, enabled = !store.serverBusy) { Text("명단 받기 및 기록 보내기") }
    if (expanded) {
        OutlinedTextField(endpoint, { endpoint = it }, label = { Text("HTTPS 서버 함수 주소") }, singleLine = true)
        OutlinedTextField(tenant, { tenant = it }, label = { Text("고객사 코드") }, singleLine = true)
        OutlinedTextField(show, { show = it }, label = { Text("공연 코드") }, singleLine = true)
        OutlinedTextField(gate, { gate = it }, label = { Text("입구 코드") }, singleLine = true)
        OutlinedTextField(token, { token = it }, label = { Text("검표기 접속 열쇠") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
        OutlinedTextField(signer, { signer = it }, label = { Text("명단 서명 공개 열쇠") }, singleLine = true)
        val key = remember { store.serverSigningKey() }
        Text("이 검표기의 공개 열쇠")
        SelectionContainer { Text(key) }
        TextButton(onClick = {
            store.configureServer(GateConfig(endpoint.trim(), tenant.trim(), show.trim(), token.trim(), signer.trim(), gate.trim()))
        }, enabled = !store.serverBusy) { Text("저장") }
        TextButton(onClick = { store.configureServer(null) }, enabled = !store.serverBusy) { Text("단독 검표로 전환") }
    }
}
