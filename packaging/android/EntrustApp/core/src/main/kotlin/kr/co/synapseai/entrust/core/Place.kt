// 공연장 반경 판정(아이폰 Shared/Location.swift 의 PlaceCheck 와 같은 기준). 위치는 폰 밖으로 보내지 않는다.
package kr.co.synapseai.entrust.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** 폰이 잡은 위치 한 점(안드로이드 Location 에서 옮겨 담음) */
data class Fix(
    val lat: Double, val lon: Double, val accuracy: Double, val timeMs: Long, val mock: Boolean,
    val speed: Double? = null, val locationIssue: LocationIssue? = null,
)

enum class LocationIssue(val message: String) {
    JUMP("위치가 너무 빠르게 바뀌었어요"),
    NETWORK_MISMATCH("위성 위치와 통신망 위치가 크게 달라요"),
    SATELLITES("위성 위치 신호를 다시 확인해 주세요"),
}

sealed class PlaceCheck {
    data class Ok(val dist: Int) : PlaceCheck()
    data class Far(val dist: Int) : PlaceCheck()
    data class Inaccurate(val acc: Int) : PlaceCheck()
    data object Simulated : PlaceCheck()
    data class Suspicious(val issue: LocationIssue) : PlaceCheck()
    data object Denied : PlaceCheck()
    data object Waiting : PlaceCheck()
    data object Stale : PlaceCheck()

    val isOK get() = this is Ok

    companion object {
        /** 두 점 사이 거리(m, 지구 반지름 6371km 하버사인) */
        fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
            val dp = Math.toRadians(lat2 - lat1); val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * r * asin(min(1.0, sqrt(a)))
        }

        private fun usable(fix: Fix) = fix.lat.isFinite() && fix.lat in -90.0..90.0 &&
            fix.lon.isFinite() && fix.lon in -180.0..180.0 && fix.accuracy.isFinite() && fix.accuracy > 0

        fun crossCheck(fix: Fix, prev: Fix?, network: Fix?, usedSatellites: Int?): LocationIssue? {
            if (!usable(fix)) return null
            if (fix.speed?.let { it > 90 } == true) return LocationIssue.JUMP
            if (prev != null && !prev.mock && usable(prev)) {
                val elapsed = (fix.timeMs - prev.timeMs) / 1000.0
                val travel = distance(fix.lat, fix.lon, prev.lat, prev.lon) - fix.accuracy - prev.accuracy
                if (elapsed > 0 && elapsed <= 60 && travel / elapsed > 90) return LocationIssue.JUMP
            }
            if (usedSatellites != null && usedSatellites in 1..3) return LocationIssue.SATELLITES
            if (network != null && !network.mock && usable(network) && network.accuracy <= 1000 &&
                kotlin.math.abs(fix.timeMs - network.timeMs) <= 15_000) {
                val separation = distance(fix.lat, fix.lon, network.lat, network.lon)
                if (separation > 1000 + fix.accuracy + network.accuracy) return LocationIssue.NETWORK_MISMATCH
            }
            return null
        }

        fun check(lat: Double, lon: Double, radius: Double, fix: Fix?, permitted: Boolean, nowMs: Long = System.currentTimeMillis()): PlaceCheck {
            if (!permitted) return Denied
            val l = fix ?: return Waiting
            if (nowMs - l.timeMs !in -5_000..60_000) return Stale
            if (l.mock) return Simulated // 위치 조작 앱 · 개발자 옵션 '가짜 위치'로 꾸민 위치
            if (!usable(l) || l.accuracy > Entrust.MAX_ACCURACY) return Inaccurate(maxOf(0, l.accuracy.toInt()))
            l.locationIssue?.let { return Suspicious(it) }
            val dist = distance(l.lat, l.lon, lat, lon)
            if (dist - min(l.accuracy, 50.0) > radius) return Far(dist.toInt())
            return Ok(dist.toInt())
        }
    }
}
