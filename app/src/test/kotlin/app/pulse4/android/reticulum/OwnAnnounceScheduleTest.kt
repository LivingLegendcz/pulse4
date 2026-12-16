package app.pulse4.android.reticulum

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OwnAnnounceScheduleTest {
    private val hour = 60 * 60_000L
    private val contact = "ab".repeat(16)

    @Test
    fun nothingIsRepeatedBeforeTheInitialAnnounceOfTheSession() {
        val s = OwnAnnounceSchedule()
        assertFalse(s.isDue(10 * hour))
        s.onAnnounceSent(10 * hour)
        s.onConnected()
        assertFalse(s.isDue(100 * hour), "a new session starts with its own initial announce")
    }

    @Test
    fun announceIsRepeatedAfterTheIntervalCountedFromTheLastOne() {
        val s = OwnAnnounceSchedule()
        s.onAnnounceSent(hour)
        assertFalse(s.isDue(hour + OwnAnnounceSchedule.INTERVAL_MS - 1))
        assertTrue(s.isDue(hour + OwnAnnounceSchedule.INTERVAL_MS))
        s.onAnnounceSent(5 * hour)
        assertFalse(s.isDue(5 * hour + 1))
    }

    @Test
    fun answeredPathRequestDoesNotBringTheAnnounceForward() {
        val s = OwnAnnounceSchedule()
        s.onAnnounceSent(hour)
        s.onPathRequested(contact, hour + 1_000)
        s.onAnnounceReceived(contact.uppercase())
        assertFalse(s.isDue(hour + OwnAnnounceSchedule.UNANSWERED_MIN_GAP_MS + 60_000))
    }

    @Test
    fun unansweredPathRequestBringsTheAnnounceForwardOncePerContactAndSession() {
        val s = OwnAnnounceSchedule()
        s.onAnnounceSent(hour)
        val asked = hour + OwnAnnounceSchedule.UNANSWERED_MIN_GAP_MS
        s.onPathRequested(contact, asked)
        assertFalse(s.isDue(asked + OwnAnnounceSchedule.UNANSWERED_AFTER_MS - 1), "the reply may still come")
        assertTrue(s.isDue(asked + OwnAnnounceSchedule.UNANSWERED_AFTER_MS))
        s.onAnnounceSent(asked + OwnAnnounceSchedule.UNANSWERED_AFTER_MS)
        s.onPathRequested(contact, asked + hour)
        assertFalse(s.isDue(asked + 2 * hour), "a contact that stays away must not cause announces again and again")
        s.onConnected()
        s.onAnnounceSent(asked + 2 * hour)
        s.onPathRequested(contact, asked + 2 * hour)
        assertTrue(s.isDue(asked + 2 * hour + OwnAnnounceSchedule.UNANSWERED_MIN_GAP_MS), "next session counts again")
    }

    @Test
    fun unansweredPathRequestWaitsForTheMinimumGapAfterTheLastAnnounce() {
        val s = OwnAnnounceSchedule()
        s.onAnnounceSent(hour)
        s.onPathRequested(contact, hour + 1_000)
        assertFalse(s.isDue(hour + OwnAnnounceSchedule.UNANSWERED_MIN_GAP_MS - 1))
        assertTrue(s.isDue(hour + OwnAnnounceSchedule.UNANSWERED_MIN_GAP_MS))
    }
}
