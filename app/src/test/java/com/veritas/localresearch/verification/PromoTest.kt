package com.veritas.localresearch.verification

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromoTest {

    private fun promo(s: String) = DeterministicVerifier.PROMO_REGEX.containsMatchIn(s)

    @Test
    fun portalSentencesAreAds() {
        assertTrue(promo("Get the best items in Examplegame unblocked and win every match."))
        assertTrue(promo("Examplegame has been played by thousands of gamers who rated it 4.2 / 5 with 1200 votes."))
        assertTrue(promo("If a top-down shooter sounds like something you would enjoy, give Examplegame a try."))
        assertTrue(promo("Character customization makes Examplegame extremely addictive."))
        assertTrue(promo("Frequent Fantasy Violence, Contains Loot Boxes."))
        assertTrue(promo("Examplegame is one of the best shooter games you can play on this site."))
        assertTrue(promo("Play Examplegame online in your browser free of charge on Example Arcade."))
        assertTrue(promo("Examplegame is a popular game from our shooter collection."))
        assertTrue(promo("Examplegame has 19 likes from 23 user ratings."))
        assertTrue(promo("Enter Examplegame codes exactly as provided; we keep the latest Examplegame codes for you."))
        assertTrue(promo("Examplegame brings the arena experience to your browser."))
    }

    @Test
    fun browserFactsStay() {
        assertFalse(promo("The client is written in JavaScript and runs in the browser with WebGL."))
        assertFalse(promo("The server returns error codes 401 and 403 when the session token is missing."))
    }

    @Test
    fun technicalSentencesStay() {
        assertFalse(promo("The client sends a ping packet to the server every five seconds."))
        assertFalse(promo("The anti-tamper module compares the code section with a copy loaded from disk."))
        assertFalse(promo("Players can form parties of up to four members before matchmaking starts."))
    }
}
