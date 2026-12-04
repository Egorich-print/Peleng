// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

data class NavSnapshot(
    val state: Int = 0,
    val accepted: Boolean = false,
    val reason: Int = 0,
    val lat: Double? = null,
    val lon: Double? = null,
    val accuracyM: Float = 0f,
    val sats: Int = 0,
    val satsAll: Int = 0,
    val destinationName: String? = null,
    val destLat: Double? = null,
    val destLon: Double? = null,
    val routeLengthM: Double? = null,
    val active: Boolean = false,
)

/** Single in-process source of truth shared by the activity and the service. */
object NavState {
    val flow = MutableStateFlow(NavSnapshot())

    fun engine(state: Int, accepted: Boolean, reason: Int, lat: Double?, lon: Double?, acc: Float) {
        flow.update {
            it.copy(
                state = state,
                accepted = accepted,
                reason = reason,
                lat = lat,
                lon = lon,
                accuracyM = acc,
            )
        }
    }

    fun quality(sats: Int, all: Int = sats) {
        flow.update { it.copy(sats = sats, satsAll = all) }
    }

    fun destination(name: String?, lat: Double?, lon: Double?, lengthM: Double?) {
        flow.update {
            it.copy(
                destinationName = name,
                destLat = lat,
                destLon = lon,
                routeLengthM = lengthM,
            )
        }
    }

    fun active(value: Boolean) {
        flow.update { it.copy(active = value) }
    }

    fun clear() {
        flow.value = NavSnapshot()
    }
}
