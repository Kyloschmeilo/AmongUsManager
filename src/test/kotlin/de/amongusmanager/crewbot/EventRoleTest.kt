package de.amongusmanager.crewbot

import de.amongusmanager.crewbot.db.Database
import de.amongusmanager.crewbot.services.EventParticipation
import de.amongusmanager.crewbot.services.participantsOfEventSummary
import de.amongusmanager.crewbot.services.planEventRole
import net.dv8tion.jda.api.EmbedBuilder
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EventRoleTest {
    private val now = Instant.parse("2026-12-11T20:00:00Z")
    private fun daysAgo(days: Long) = now - Duration.ofDays(days)

    @Test
    fun roleGoesToRecentParticipantsAndIsTakenAfterThreeWeeks() {
        val last = mapOf(1L to daysAgo(1), 2L to daysAgo(20), 3L to daysAgo(22), 4L to daysAgo(30))
        val plan = planEventRole(
            members = setOf(1L, 2L, 3L, 4L, 5L),
            holders = setOf(2L, 3L, 5L),
            lastParticipation = last,
            now = now,
            mayRemove = true,
        )
        assertEquals(setOf(1L), plan.add) // 2 hat sie schon
        assertEquals(setOf(3L, 5L), plan.remove) // 3: 22 Tage her, 5: nie dabei; 4 hat sie nicht
    }

    @Test
    fun nothingIsTakenBeforeOldEventsWereCollected() {
        val plan = planEventRole(setOf(1L, 2L), setOf(2L), mapOf(1L to daysAgo(2)), now, mayRemove = false)
        assertEquals(setOf(1L), plan.add)
        assertTrue(plan.remove.isEmpty())
    }

    @Test
    fun participationIsStoredWithNewestTime() {
        val db = Database.inMemory()
        val store = EventParticipation(db)
        store.record(listOf(1L, 2L), daysAgo(5), now)
        store.record(listOf(1L), daysAgo(10), now) // älter → bleibt bei 5 Tagen
        store.record(listOf(3L), daysAgo(100), now) // zu alt zum Aufheben
        val last = store.lastParticipation()
        assertEquals(daysAgo(5), last[1L])
        assertEquals(daysAgo(5), last[2L])
        assertFalse(3L in last)

        assertFalse(store.backfillDone)
        store.backfillDone = true
        assertTrue(EventParticipation(db).backfillDone)
    }

    @Test
    fun readsParticipantsFromEventSummary() {
        // gleiche Form wie payAttendance in EventsModule
        val embed = EmbedBuilder()
            .setTitle("🏁 Event beendet – Danke fürs Mitspielen!")
            .addField("✅ Dabei gewesen (+10 XP)", "<@111>\n<@222> 🎊 Level 4!", false)
            .addField("👻 Nicht erschienen", "<@333>", false)
            .build()
        assertEquals(setOf(111L, 222L), participantsOfEventSummary(embed))
        assertTrue(participantsOfEventSummary(EmbedBuilder().setTitle("Anderes").addField("✅ Dabei gewesen", "<@1>", false).build()).isEmpty())
        assertTrue(participantsOfEventSummary(null).isEmpty())
    }
}
