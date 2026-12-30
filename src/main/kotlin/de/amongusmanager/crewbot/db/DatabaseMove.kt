/*
 * Umzug in eine neue Datenbank: Startet der Bot mit einer leeren PostgreSQL- oder MySQL-Datenbank, kopiert er
 * beim ersten Start alle Daten hinein – aus der alten Server-Datenbank (OLD_DB_* in der .env, z.B. MySQL des
 * Panels → PostgreSQL) oder sonst aus der SQLite-Datei data/crewbot.db. Die Quelle bleibt unverändert.
 * Ohne Quelle übernimmt danach wie gewohnt der JSON-Import.
 */
package de.amongusmanager.crewbot.db

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

object DatabaseMove {
    private val log = LoggerFactory.getLogger(DatabaseMove::class.java)

    /**
     * Alle Tabellen des Bots in der Reihenfolge der Fremdschlüssel (erst die Haupttabellen, dann die abhängigen),
     * je mit einer eindeutigen Sortierung zum seitenweisen Lesen. `web_requests` fehlt bewusst (nur kurzlebige Aufträge).
     */
    val TABLES: List<Pair<String, String>> = listOf(
        "settings" to "`key`",
        "players" to "id",
        "bets" to "id",
        "events" to "message_id",
        "event_attendance" to "rowid",
        "friend_links" to "rowid",
        "game_stats" to "user_id",
        "mod_rounds" to "id",
        "mod_round_awards" to "game_id, seq",
        "mod_round_bets" to "game_id, seq",
        "mod_round_stats" to "rowid",
        "mod_round_achievements" to "game_id, seq",
        "round_history" to "id",
        "round_history_players" to "round_id, seq",
        "round_history_kills" to "round_id, seq",
        "round_history_meetings" to "round_id, seq",
        "round_history_votes" to "round_id, meeting_seq, seq",
        "achievements" to "rowid",
        "game_settings" to "id",
        "game_setting_options" to "seq",
        "game_setting_roles" to "seq",
        "role_wishes" to "id",
        "round_raw" to "game_id",
    )

    /** In MySQL/PostgreSQL eigene Spalte `rowid` (Reihenfolge), in SQLite die eingebaute rowid. */
    private val ROWID_TABLES = setOf("event_attendance", "friend_links", "mod_round_stats", "achievements")

    /** Zeilen je Leseschritt – Runden-Rohdaten sind groß (bis mehrere MB je Runde). */
    private fun pageSize(table: String): Int = if (table == "round_raw") 20 else 500

    /**
     * Kopiert die Daten in [target], falls diese noch leer ist: aus [oldServer] (falls angegeben), sonst aus der
     * SQLite-Datei [sqliteFile]. [oldServer] wird ohne Schema-Änderungen geöffnet. Liefert die Anzahl kopierter Zeilen oder null (nichts zu tun).
     */
    fun copyIfNeeded(target: Database, sqliteFile: Path, oldServer: (() -> Database)? = null): Int? {
        if (!target.dialect.isServer) return null
        if (!isEmpty(target)) return null
        if (oldServer != null) {
            oldServer().use { source ->
                if (isEmpty(source)) {
                    log.warn("📦 Die alte Datenbank ({}) ist leer – nichts zu übernehmen.", source.description)
                    return null
                }
                log.info("📦 Übernehme die Daten aus {} nach {} …", source.description, target.description)
                val copied = copy(source, target)
                log.info("📦 {} Zeilen übernommen. Die alte Datenbank bleibt unverändert.", copied)
                return copied
            }
        }
        if (!Files.exists(sqliteFile)) return null
        Database.open(sqliteFile).use { source ->
            if (isEmpty(source)) return null
            log.info("📦 Übernehme die Daten aus {} nach {} …", sqliteFile, target.description)
            val copied = copy(source, target)
            log.info("📦 {} Zeilen übernommen. {} bleibt als Backup liegen.", copied, sqliteFile.fileName)
            return copied
        }
    }

    /** Kopiert alle Tabellen (in einer Transaktion der Ziel-Datenbank, die dafür leer sein muss). */
    fun copy(source: Database, target: Database): Int = target.transaction {
        var total = 0
        val available = source.tableNames().map { it.lowercase() }.toSet()
        for ((table, order) in TABLES) {
            if (table !in available) continue // ältere Datenbank ohne diese Tabelle
            val columns = if (source.dialect == Dialect.SQLITE && table in ROWID_TABLES) "rowid AS rowid, *" else "*"
            val size = pageSize(table)
            var offset = 0
            while (true) {
                val rows = source.queryRaw("SELECT $columns FROM $table ORDER BY $order LIMIT $size OFFSET $offset")
                if (rows.isEmpty()) break
                val names = rows.first().keys.map { it.lowercase() }
                val sql = "INSERT INTO $table (${names.joinToString(", ") { "`$it`" }}) " +
                    "VALUES (${names.joinToString(", ") { "?" }})"
                target.batch(sql, rows.map { row -> row.values.toList() })
                total += rows.size
                offset += rows.size
                if (rows.size < size) break
            }
        }
        if (target.dialect == Dialect.POSTGRES) resetIdentities(target)
        total
    }

    /**
     * PostgreSQL zählt automatische IDs nicht hinter übernommene Werte weiter (MySQL schon): jede Identity-Spalte
     * auf den größten vorhandenen Wert setzen, damit neue Zeilen keine doppelten IDs bekommen.
     */
    private fun resetIdentities(db: Database) {
        val identities = db.query(
            "SELECT table_name, column_name FROM information_schema.columns " +
                "WHERE table_schema = current_schema() AND is_identity = 'YES'",
        ) { it.string("table_name") to it.string("column_name") }
        for ((table, column) in identities) {
            db.query(
                "SELECT setval(pg_get_serial_sequence('$table', '$column'), COALESCE((SELECT MAX($column) FROM $table), 0) + 1, false) AS v",
            ) { it.long("v") }
        }
    }

    /** Leer = noch keine Tabellen des Bots (frisch angelegte Datenbank) oder weder Import-Marker noch Spieler. */
    private fun isEmpty(db: Database): Boolean {
        val tables = db.tableNames().map { it.lowercase() }.toSet()
        if ("settings" !in tables || "players" !in tables) return true
        return db.getSetting(JsonImport.MARKER) == null && count(db, "players") == 0
    }

    private fun count(db: Database, table: String): Int =
        db.queryOne("SELECT COUNT(*) AS n FROM $table") { it.int("n") } ?: 0
}
