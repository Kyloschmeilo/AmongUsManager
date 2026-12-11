/*
 * Event-Rolle (Kilian, 11.12.2026: „Alle Spieler die innerhalb von 3 Wochen an einem Event teil genommen haben sollen
 * diese Rolle im DC bekommen“): wer in den letzten `Rules.EVENT_ROLE_DAYS` Tagen bei einem Event dabei war, hat
 * `Roles.EVENT_PARTICIPANT`; wer so lange nicht mehr dabei war, verliert sie wieder.
 *
 * „Dabei gewesen“ = wie bei den Event-XP: beim Event angemeldet UND mindestens `EVENT_MIN_ATTENDANCE_MINUTES` im
 * Voice (die Leute unter „✅ Dabei gewesen“ in der Nachricht „🏁 Event beendet“). Die Events selbst löscht der Bot nach
 * dem Abschluss, deshalb merkt er sich je Spieler die letzte Teilnahme in `settings` (`events.last_participation`,
 * JSON {Discord-ID: Epoch-Millis}).
 *
 * Teilnahmen von vor diesem Feature holt der Bot einmal aus den „Event beendet“-Nachrichten der letzten 3 Wochen
 * (Marker `events.participation_backfill`). Bis das geklappt hat, vergibt er nur und nimmt niemandem die Rolle weg.
 * Abgleich: beim Start, jede Stunde und direkt nach jedem Event.
 */
package de.amongusmanager.crewbot.services

import de.amongusmanager.crewbot.Roles
import de.amongusmanager.crewbot.Rules
import de.amongusmanager.crewbot.core.await
import de.amongusmanager.crewbot.core.describe
import de.amongusmanager.crewbot.core.isForbidden
import de.amongusmanager.crewbot.core.isNotFound
import de.amongusmanager.crewbot.core.parseJsonOrNull
import de.amongusmanager.crewbot.core.rethrowIfCancelled
import de.amongusmanager.crewbot.db.Database
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.MessageEmbed
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/** Was der Abgleich ändern soll. */
data class EventRolePlan(val add: Set<Long>, val remove: Set<Long>)

/**
 * Reine Regel: [members] = alle Mitglieder (ohne Bots), [holders] = wer die Rolle hat, [lastParticipation] = letzte
 * Teilnahme je Discord-ID. Weggenommen wird nur mit [mayRemove] (erst wenn die alten Teilnahmen nachgeholt sind).
 */
fun planEventRole(
    members: Set<Long>,
    holders: Set<Long>,
    lastParticipation: Map<Long, Instant>,
    now: Instant,
    mayRemove: Boolean,
    days: Long = Rules.EVENT_ROLE_DAYS,
): EventRolePlan {
    val cutoff = now - Duration.ofDays(days)
    val qualified = members.filterTo(HashSet()) { id -> lastParticipation[id]?.let { it > cutoff } == true }
    val add = qualified - holders
    val remove = if (mayRemove) holders.filterTo(HashSet()) { it in members && it !in qualified } else emptySet()
    return EventRolePlan(add, remove)
}

/** Spieler aus „✅ Dabei gewesen“ einer „🏁 Event beendet“-Nachricht des Bots (leer, wenn es keine ist). */
fun participantsOfEventSummary(embed: MessageEmbed?): Set<Long> {
    if (embed?.title?.startsWith(EventParticipation.SUMMARY_TITLE) != true) return emptySet()
    val text = embed.fields.filter { it.name?.startsWith(EventParticipation.PRESENT_FIELD) == true }.joinToString("\n") { it.value.orEmpty() }
    return Regex("<@!?(\\d+)>").findAll(text).mapNotNullTo(LinkedHashSet()) { it.groupValues[1].toLongOrNull() }
}

/** Letzte Event-Teilnahme je Spieler (Datenbank-Teil, ohne Discord). */
class EventParticipation(private val db: Database) {

    fun lastParticipation(): Map<Long, Instant> {
        val obj = db.getSetting(KEY)?.let { parseJsonOrNull(it) } as? JsonObject ?: return emptyMap()
        return obj.entries.mapNotNull { (key, value) ->
            val id = key.toLongOrNull() ?: return@mapNotNull null
            val millis = (value as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            id to Instant.ofEpochMilli(millis)
        }.toMap()
    }

    /** Merkt sich die Teilnahme (neuere Zeit gewinnt). Einträge älter als 90 Tage fliegen raus. */
    fun record(userIds: Collection<Long>, at: Instant, now: Instant = Instant.now()) {
        if (userIds.isEmpty()) return
        db.transaction {
            val current = HashMap(lastParticipation())
            for (id in userIds) {
                val old = current[id]
                if (old == null || old < at) current[id] = at
            }
            val keepAfter = now - Duration.ofDays(KEEP_DAYS)
            val kept = current.filterValues { it > keepAfter }.toSortedMap()
            db.setSetting(KEY, JsonObject(kept.entries.associate { (id, t) -> id.toString() to JsonPrimitive(t.toEpochMilli()) }).toString())
        }
    }

    var backfillDone: Boolean
        get() = db.getSetting(BACKFILL_KEY) != null
        set(value) = db.setSetting(BACKFILL_KEY, if (value) "1" else null)

    companion object {
        const val KEY = "events.last_participation"
        const val BACKFILL_KEY = "events.participation_backfill"
        const val KEEP_DAYS = 90L
        const val SUMMARY_TITLE = "🏁 Event beendet"
        const val PRESENT_FIELD = "✅ Dabei gewesen"
    }
}

/** Discord-Teil: Rolle vergeben/wegnehmen, alte Teilnahmen nachholen. */
class EventRoleService(private val participation: EventParticipation, private val roleId: Long = Roles.EVENT_PARTICIPANT) {
    private val log = LoggerFactory.getLogger(EventRoleService::class.java)
    private var warnedMissing = false
    private var warnedForbidden = false
    private val running = Mutex() // Start, Stunden-Takt und Event-Ende nie gleichzeitig

    /** Abgleich für alle Mitglieder von [guild]. Läuft nie doppelt gleichzeitig. */
    suspend fun sync(guild: Guild, now: Instant = Instant.now()) = running.withLock { syncLocked(guild, now) }

    private suspend fun syncLocked(guild: Guild, now: Instant) {
        val role = guild.getRoleById(roleId)
        if (role == null) {
            if (!warnedMissing) {
                warnedMissing = true
                log.warn("Event-Rolle {} gibt es auf dem Server {} nicht.", roleId, guild.name)
            }
            return
        }
        if (!participation.backfillDone) backfill(guild, now)

        val members = guild.members.filter { !it.user.isBot }
        val plan = planEventRole(
            members = members.mapTo(HashSet()) { it.idLong },
            holders = members.filter { m -> m.roles.any { it.idLong == roleId } }.mapTo(HashSet()) { it.idLong },
            lastParticipation = participation.lastParticipation(),
            now = now,
            mayRemove = participation.backfillDone,
        )
        var added = 0
        var removed = 0
        for (id in plan.add) if (change(guild, id, add = true)) added++
        for (id in plan.remove) if (change(guild, id, add = false)) removed++
        if (added > 0 || removed > 0) log.info("🏷️ Event-Rolle: {} vergeben, {} entfernt.", added, removed)
    }

    private suspend fun change(guild: Guild, userId: Long, add: Boolean): Boolean {
        val role = guild.getRoleById(roleId) ?: return false
        val member = guild.getMemberById(userId) ?: return false
        return try {
            val reason = if (add) "Event-Teilnahme in den letzten ${Rules.EVENT_ROLE_DAYS} Tagen"
            else "Seit ${Rules.EVENT_ROLE_DAYS} Tagen bei keinem Event"
            if (add) guild.addRoleToMember(member, role).reason(reason).await()
            else guild.removeRoleFromMember(member, role).reason(reason).await()
            true
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            when {
                e.isNotFound() -> Unit
                e.isForbidden() -> if (!warnedForbidden) { // auch Rollen-Hierarchie (PermissionException)
                    warnedForbidden = true
                    log.warn("Event-Rolle: keine Rechte ({}) – Bot-Rolle über die Event-Rolle schieben.", e.describe())
                }
                else -> log.warn("Event-Rolle für {} fehlgeschlagen: {}", member.user.name, e.describe())
            }
            false
        }
    }

    /**
     * Holt Teilnahmen der letzten [Rules.EVENT_ROLE_DAYS] Tage aus den „Event beendet“-Nachrichten des Bots in allen
     * lesbaren Text-Channels. Klappt es überall, wird es nicht wiederholt; sonst beim nächsten Abgleich erneut.
     */
    private suspend fun backfill(guild: Guild, now: Instant) {
        val cutoff = now - Duration.ofDays(Rules.EVENT_ROLE_DAYS)
        val self = guild.selfMember
        var failed = false
        var found = 0
        for (channel in guild.textChannels) {
            if (!self.hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)) continue
            try {
                val messages: List<Message> = channel.iterableHistory.cache(false)
                    .takeWhileAsync { it.timeCreated.toInstant() > cutoff }.await()
                for (message in messages) {
                    if (message.author.idLong != self.idLong) continue
                    val ids = participantsOfEventSummary(message.embeds.firstOrNull())
                    if (ids.isEmpty()) continue
                    participation.record(ids, message.timeCreated.toInstant(), now)
                    found++
                }
            } catch (e: Exception) {
                e.rethrowIfCancelled()
                failed = true
                log.warn("Event-Rolle: Verlauf von #{} nicht lesbar: {}", channel.name, e.describe())
            }
        }
        if (!failed) participation.backfillDone = true
        log.info("🏷️ Event-Rolle: {} beendete Events der letzten {} Tage nachgeholt.", found, Rules.EVENT_ROLE_DAYS)
    }
}
