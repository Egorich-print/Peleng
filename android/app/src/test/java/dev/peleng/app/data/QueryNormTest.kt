// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryNormTest {
    @Test
    fun houseNumbersAreCanonical() {
        assertEquals("14к2", QueryNorm.canonicalHouse("14 к 2"))
        assertEquals("14к2", QueryNorm.canonicalHouse("14к2"))
        assertEquals("14к2", QueryNorm.canonicalHouse("14 корп. 2"))
        assertEquals("27к1", QueryNorm.canonicalHouse("27 к. 1"))
        assertEquals("21/1", QueryNorm.canonicalHouse("21/1"))
        assertEquals("58/3с5", QueryNorm.canonicalHouse("58/3c5"))
        assertEquals("14к2", QueryNorm.canonicalHouse("14 k2"))
    }

    @Test
    fun abbreviationsBecomeFullWords() {
        val groups = QueryNorm.tokenGroups("перервинский б-р 14 к 2")
        assertTrue(groups.any { it.contains("бульвар") })
        assertTrue(groups.any { it.contains("14к2") })
        assertEquals(listOf("улица"), QueryNorm.tokenGroups("ул").first())
    }

    @Test
    fun typoDistanceWorks() {
        assertEquals(1, QueryNorm.distance("перервенский", "перервинский"))
        assertEquals(1, QueryNorm.distance("люблина", "люблино"))
        assertTrue(QueryNorm.distance("москва", "петербург") > 2)
    }

    @Test
    fun rankingPrefersMetroThenAddresses() {
        val metro = QueryNorm.score(prio = 0, matchedTokens = 1, exact = true, distanceM = 500.0)
        val poi = QueryNorm.score(prio = 3, matchedTokens = 1, exact = true, distanceM = 500.0)
        val address = QueryNorm.score(prio = 1, matchedTokens = 2, exact = true, distanceM = 500.0)
        assertTrue(metro > poi)
        assertTrue(address > poi)
    }
}
