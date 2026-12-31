package com.spop.poverlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboundTransportServiceTest {

    @Test
    fun deniedPromotionStopsOnceAndRejectsQueuedStarts() {
        for (reason in listOf(IllegalStateException("background"), SecurityException("permission"))) {
            var attempts = 0
            val denials = mutableListOf<RuntimeException>()
            val foreground = OutboundTransportService.ForegroundNotification(
                post = { attempts++; throw reason },
                onDenied = { denials.add(it) },
            )

            assertFalse(foreground.ensure("DirCon"))
            assertFalse(foreground.ensure("BLE · DirCon"))
            assertEquals(1, attempts)
            assertEquals(listOf(reason), denials)
        }
    }

    @Test
    fun repeatedStartsOnlyPromoteWhenNotificationChanges() {
        val posted = mutableListOf<String>()
        val foreground = OutboundTransportService.ForegroundNotification(
            post = { posted.add(it) },
            onDenied = { throw it },
        )

        assertTrue(foreground.ensure("DirCon"))
        assertTrue(foreground.ensure("DirCon"))
        assertTrue(foreground.ensure("BLE · DirCon"))
        assertEquals(listOf("DirCon", "BLE · DirCon"), posted)
    }

    @Test
    fun deniedUpdateCannotResumeAnEarlierNotification() {
        var stops = 0
        val foreground = OutboundTransportService.ForegroundNotification(
            post = { if (it == "BLE") throw SecurityException("permission") },
            onDenied = { stops++ },
        )
        assertTrue(foreground.ensure("DirCon"))
        assertFalse(foreground.ensure("BLE"))
        assertFalse(foreground.ensure("DirCon"))
        assertEquals(1, stops)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidNotificationErrorsAreNotSwallowed() {
        val foreground = OutboundTransportService.ForegroundNotification(
            post = { throw IllegalArgumentException("bad service type") },
            onDenied = { error("unexpected denial") },
        )
        foreground.ensure("DirCon")
    }

    @Test
    fun shouldRun_trueWhenAnyOutboundTransportEnabledWithoutOverlay() {
        assertTrue(
            OutboundTransportService.shouldRun(
                bleActive = true,
                dirConEnabled = false,
                antActive = false,
                overlayRunning = false,
                isEmulated = false,
            )
        )
        assertTrue(
            OutboundTransportService.shouldRun(
                bleActive = false,
                dirConEnabled = true,
                antActive = false,
                overlayRunning = false,
                isEmulated = false,
            )
        )
        assertTrue(
            OutboundTransportService.shouldRun(
                bleActive = false,
                dirConEnabled = false,
                antActive = true,
                overlayRunning = false,
                isEmulated = false,
            )
        )
    }

    @Test
    fun shouldRun_falseWhenOverlayOwnsForeground() {
        assertFalse(
            OutboundTransportService.shouldRun(
                bleActive = true,
                dirConEnabled = true,
                antActive = true,
                overlayRunning = true,
                isEmulated = false,
            )
        )
    }

    @Test
    fun shouldRun_falseWhenAllTransportsOffOrEmulated() {
        assertFalse(
            OutboundTransportService.shouldRun(
                bleActive = false,
                dirConEnabled = false,
                antActive = false,
                overlayRunning = false,
                isEmulated = false,
            )
        )
        assertFalse(
            OutboundTransportService.shouldRun(
                bleActive = true,
                dirConEnabled = true,
                antActive = false,
                overlayRunning = false,
                isEmulated = true,
            )
        )
        assertFalse(
            OutboundTransportService.shouldRun(
                bleActive = true,
                dirConEnabled = true,
                antActive = true,
                overlayRunning = false,
                isEmulated = false,
                isQuitting = true,
            )
        )
    }

    @Test
    fun notificationText_listsActiveTransports() {
        assertEquals(
            "BLE · DirCon active · Tap to open",
            OutboundTransportService.notificationText(
                bleActive = true,
                dirConEnabled = true,
                antActive = false,
            )
        )
        assertEquals(
            "ANT+ active · Tap to open",
            OutboundTransportService.notificationText(
                bleActive = false,
                dirConEnabled = false,
                antActive = true,
            )
        )
        assertEquals(
            "Broadcasting bike sensors · Tap to open",
            OutboundTransportService.notificationText(
                bleActive = false,
                dirConEnabled = false,
                antActive = false,
            )
        )
    }
}
