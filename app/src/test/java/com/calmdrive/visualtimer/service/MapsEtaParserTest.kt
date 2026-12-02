package com.calmdrive.visualtimer.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapsEtaParserTest {

    @Test
    fun `parses standard Google Maps 22 minute navigation ETA`() {
        val parsed = MapsEtaParser.parseNavigationEta(
            textFragments = listOf(
                "22 min · 14 mi · 11:15 AM ETA",
                "Turn right onto Oak St"
            ),
            isOngoing = true,
            isNavigationCategory = true,
            hasExitNavigationAction = true
        )

        assertEquals(22, parsed?.etaMinutes)
    }

    @Test
    fun `parses hour and minute ETA formats`() {
        val hrMin = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("1 hr 22 min · 78 mi · 12:30 PM"),
            isOngoing = true,
            isNavigationCategory = true
        )
        assertEquals(82, hrMin?.etaMinutes)

        val compact = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("1 h 5 m · 60 km"),
            isOngoing = true,
            hasExitNavigationAction = true
        )
        assertEquals(65, compact?.etaMinutes)
    }

    @Test
    fun `parses less than 1 minute as 1 minute`() {
        val symbol = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("< 1 min · 0.1 mi"),
            isOngoing = true,
            isNavigationCategory = true
        )
        assertEquals(1, symbol?.etaMinutes)

        val words = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("Less than 1 min · Arriving"),
            isOngoing = true,
            isNavigationCategory = true
        )
        assertEquals(1, words?.etaMinutes)
    }

    @Test
    fun `ignores non-navigation Google Maps notifications`() {
        val reviewPrompt = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("Rate your visit to Target", "Visited 22 min ago"),
            isOngoing = false,
            isNavigationCategory = false,
            hasExitNavigationAction = false
        )
        assertNull(reviewPrompt)

        val offlinePrompt = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("Offline maps updated", "5 min ago"),
            isOngoing = false,
            isNavigationCategory = false,
            hasExitNavigationAction = false
        )
        assertNull(offlinePrompt)
    }

    @Test
    fun `does not confuse metric turn distance in meters with minutes`() {
        val parsed500 = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("In 500 m, turn left onto Main St", "22 min · 14 km"),
            isOngoing = true,
            isNavigationCategory = true
        )
        assertEquals(22, parsed500?.etaMinutes)

        val parsed100 = MapsEtaParser.parseNavigationEta(
            textFragments = listOf("In 100 m, turn right onto Oak Ave", "22 min · 14 km · 11:15 AM"),
            isOngoing = true,
            isNavigationCategory = true
        )
        assertEquals(22, parsed100?.etaMinutes)
    }
}
