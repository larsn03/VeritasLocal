package com.veritas.localresearch.pipeline

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalFilterTest {

    @Test
    fun cookieAndAdTextIsNoFact() {
        assertTrue(DeepResearchEngine.isBoilerplate("We use this information to enhance content, advertising, and other services on the site."))
        assertTrue(DeepResearchEngine.isBoilerplate("We use cookies to improve your experience on this website today."))
    }

    @Test
    fun promoAndListIntroAreNoFacts() {
        assertTrue(DeepResearchEngine.isBoilerplate("Take part in some of the most epic online battles you’ve ever witnessed with friends."))
        assertTrue(DeepResearchEngine.isBoilerplate("Play Example Arena on PC and Mac with keyboard and mouse controls."))
        assertTrue(DeepResearchEngine.isBoilerplate("Example Arena offers several ways to play depending on your preferred style:"))
    }

    @Test
    fun plainFactsStay() {
        assertFalse(DeepResearchEngine.isBoilerplate("A home battery stores surplus solar power for use in the evening hours."))
        assertFalse(DeepResearchEngine.isBoilerplate("The game client sends position updates to the server twenty times per second."))
    }
}
