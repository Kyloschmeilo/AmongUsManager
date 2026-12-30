package de.amongusmanager.crewbot

import de.amongusmanager.crewbot.db.Database
import de.amongusmanager.crewbot.db.DatabaseMove
import de.amongusmanager.crewbot.db.Dialect
import de.amongusmanager.crewbot.db.JsonImport
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Dieselben Tests wie mit SQLite und MariaDB – diesmal gegen einen echten PostgreSQL-Server.

class PostgresPipelineGoldenTest : PipelineGoldenTest() {
    override fun newDb(): Database = TestPostgres.newDatabase()
}

class PostgresImportGoldenTest : ImportGoldenTest() {
    override fun newDb(): Database = TestPostgres.newDatabase()
}

class PostgresServiceBehaviorTest : ServiceBehaviorTest() {
    override fun newDb(): Database = TestPostgres.newDatabase()
}

class PostgresRoleWishTest : RoleWishTest() {
    override fun newDb(): Database = TestPostgres.newDatabase()
}

class PostgresTheOtherRolesTest : TheOtherRolesTest() {
    override fun newDb(): Database = TestPostgres.newDatabase()
}

class PostgresRoundFormatV2Test : RoundFormatV2Test() {
    override fun newDb(): Database = TestPostgres.newDatabase()
}

class PostgresStatsWebsiteTest : StatsWebsiteTest() {
    override fun newDatabases(): Pair<Database, () -> Database> = TestPostgres.newDatabaseWithReader()
    override fun emptyReadOnly(): Database = TestPostgres.emptyReadOnly()
}

class PostgresWebControlTest : WebControlTest() {
    override fun newDatabases(): Pair<Database, () -> Database> = TestPostgres.newDatabaseWithWriter()
}

class PostgresModApiTest : ModApiTest() {
    override fun newDatabases(): Pair<Database, () -> Database> = TestPostgres.newDatabaseWithWriter()
}

class PostgresLiveLobbiesTest : LiveLobbiesTest() {
    override fun newDatabases(): Pair<Database, () -> Database> = TestPostgres.newDatabaseWithWriter()
}

class PostgresDialectTest {
    @Test
    fun rewritesSqlForPostgres() {
        assertEquals("SELECT \"value\" FROM settings WHERE \"key\" = ?", Database.postgresSql("SELECT `value` FROM settings WHERE `key` = ?"))
        assertEquals(
            "INSERT INTO players (user_id) VALUES (?) ON CONFLICT DO NOTHING",
            Database.postgresSql("INSERT IGNORE INTO players (user_id) VALUES (?)"),
        )
        assertEquals("INSERT INTO a (x) VALUES (?)", Database.postgresSql("INSERT INTO a (x) VALUES (?)"))
    }

    @Test
    fun readOnlyConnectionCannotWrite() {
        val (db, reader) = TestPostgres.newDatabaseWithReader()
        db.setSetting("a", "1")
        reader().use { ro ->
            assertEquals("1", ro.getSetting("a"))
            assertTrue(runCatching { ro.setSetting("a", "2") }.isFailure, "Nur-Lese-Verbindung darf nicht schreiben")
        }
        assertEquals("1", db.getSetting("a"))
        db.close()
    }

    @Test
    fun reconnectsAfterLostConnection() {
        val name = TestPostgres.createDatabase()
        val db = Database.postgres(TestPostgres.host, name, TestPostgres.USER, "")
        db.setSetting("vorher", "x")
        // alle Verbindungen dieser Datenbank vom Server aus trennen (wie ein Neustart/Timeout)
        Database.postgres(TestPostgres.host, "postgres", TestPostgres.USER, "", migrate = false).use { admin ->
            admin.query(
                "SELECT pg_terminate_backend(pid) AS ok FROM pg_stat_activity WHERE datname = ? AND pid <> pg_backend_pid()", name,
            ) { it.bool("ok") }
        }
        assertEquals("x", db.getSetting("vorher"), "Abfrage nach Verbindungsabbruch klappt wieder")
        db.close()
    }

    @Test
    fun writeAfterTerminatedSessionIsAppliedOnce() {
        val name = TestPostgres.createDatabase()
        val db = Database.postgres(TestPostgres.host, name, TestPostgres.USER, "")
        val levels = de.amongusmanager.crewbot.services.LevelService(db)
        levels.addXp(7, 10)
        Database.postgres(TestPostgres.host, "postgres", TestPostgres.USER, "", migrate = false).use { admin ->
            admin.query(
                "SELECT pg_terminate_backend(pid) AS ok FROM pg_stat_activity WHERE datname = ? AND pid <> pg_backend_pid()", name,
            ) { it.bool("ok") }
        }
        // Sitzung wurde beendet, bevor das UPDATE lief → nichts gespeichert, Wiederholung ist sicher und zählt genau einmal
        db.update("UPDATE players SET xp = xp + 5 WHERE user_id = ?", 7L)
        assertEquals(15, db.queryOne("SELECT xp FROM players WHERE user_id = ?", 7L) { it.int("xp") })
        db.close()
    }

    @Test
    fun onlySafeConnectionErrorsRepeatWrites() {
        val db = TestPostgres.newDatabase()
        assertTrue(db.notApplied(java.sql.SQLException("weg", "57P01")), "Server hat die Sitzung beendet")
        assertTrue(db.notApplied(java.sql.SQLException("zu", "08003")), "Verbindung war schon zu")
        assertTrue(!db.notApplied(java.sql.SQLException("Timeout", "08006")), "Abbruch beim Warten auf die Antwort: evtl. gespeichert")
        db.close()
    }
}

/** Umzug einer bestehenden Datenbank (SQLite-Datei oder MySQL/MariaDB) nach PostgreSQL. */
class PostgresMoveTest {
    private val pipeline = Golden.section("pipeline")
    private val extra = pipeline["import_extra"]!!.obj

    private fun filledSqlite(): Path {
        val file = Files.createTempDirectory("crewbot-copy").resolve("crewbot.db")
        Database.open(file).use { sqlite -> fill(sqlite) }
        return file
    }

    private fun fill(db: Database) {
        JsonImport.runIfNeeded(db, Golden.dir.resolve("import"))
        val s = TestServices(db)
        s.archive.store("raw-1", 2, """{"gameId":"raw-1","text":"äöü 🎉"}""")
        s.archive.store("raw-2", 2, "{}".padEnd(50_000, ' '))
        s.archive.markUndone("raw-2")
    }

    private fun checkCopied(pg: Database) {
        assertEquals(Dialect.POSTGRES, pg.dialect)
        val s = TestServices(pg)
        s.assertState(extra["state"]!!, "Nach dem Umzug nach PostgreSQL")
        assertEquals(1499999999999999999L, s.modSettings.webhookId)
        assertEquals(3, s.events.all().size)
        assertNotNull(s.gameSettings.latest)
        assertEquals(2, s.archive.count(), "Runden-Rohdaten (Website) kommen mit")
        assertEquals("""{"gameId":"raw-1","text":"äöü 🎉"}""", s.archive.get("raw-1")!!.json)
        assertTrue(s.archive.get("raw-2")!!.undone)

        // Neue Zeilen bekommen danach weiter passende IDs (Identity hinter den kopierten)
        s.modRounds.undo(extra["undo_game_id"]!!.str)
        s.assertState(extra["after_undo"]!!, "Zurücksetzen nach dem Umzug")
        s.levels.addXp(424242, 5)
        s.links.link("neu#1234", 424242)
        assertEquals("neu#1234", s.links().last().first)
        val maxId = pg.queryOne("SELECT MAX(id) AS m FROM players") { it.long("m") }!!
        assertEquals(maxId, pg.queryOne("SELECT id FROM players WHERE user_id = ?", 424242L) { it.long("id") })
    }

    @Test
    fun copiesSqliteFile() {
        val file = filledSqlite()
        val pg = TestPostgres.newDatabase()
        assertNotNull(DatabaseMove.copyIfNeeded(pg, file), "Kopie muss laufen")
        assertNull(DatabaseMove.copyIfNeeded(pg, file), "Zweiter Start kopiert nicht erneut")
        assertNull(JsonImport.runIfNeeded(pg, Golden.dir.resolve("import")), "JSON-Import nach der Kopie nicht mehr nötig")
        checkCopied(pg)
        pg.close()
    }

    @Test
    fun copiesMysqlDatabase() {
        val mysql = TestMariaDb.newDatabase()
        fill(mysql)
        val name = mysql.description.substringAfter("MySQL ").substringBefore(" auf")
        mysql.close()
        val missingFile = Files.createTempDirectory("crewbot-none").resolve("crewbot.db")

        val pg = TestPostgres.newDatabase()
        val old = { Database.mysql("localhost:${TestMariaDb.port}", name, "root", "", migrate = false) }
        assertNotNull(DatabaseMove.copyIfNeeded(pg, missingFile, old), "Kopie aus MySQL muss laufen")
        assertNull(DatabaseMove.copyIfNeeded(pg, missingFile, old), "Zweiter Start kopiert nicht erneut")
        checkCopied(pg)
        pg.close()

        // die alte Datenbank bleibt unverändert
        Database.mysql("localhost:${TestMariaDb.port}", name, "root", "", readOnly = true).use { check ->
            assertEquals(0, check.queryOne("SELECT COUNT(*) AS n FROM players WHERE user_id = 424242") { it.int("n") })
        }
    }

    @Test
    fun copiesPostgresBackToMysql() {
        // Rückweg (falls PostgreSQL wieder weg soll): gleiche Kopie, andere Richtung
        val pg = TestPostgres.newDatabase()
        fill(pg)
        val name = pg.description.substringAfter("PostgreSQL ").substringBefore(" auf")
        pg.close()
        val mysql = TestMariaDb.newDatabase()
        val missingFile = Files.createTempDirectory("crewbot-none").resolve("crewbot.db")
        assertNotNull(DatabaseMove.copyIfNeeded(mysql, missingFile) { Database.postgres(TestPostgres.host, name, TestPostgres.USER, "", migrate = false) })
        TestServices(mysql).assertState(extra["state"]!!, "Nach dem Umzug PostgreSQL → MySQL")
        assertEquals(2, TestServices(mysql).archive.count())
        mysql.close()
    }

    @Test
    fun oldDatabaseWithoutTablesIsNotCopied() {
        val mysqlName = TestMariaDb.emptyReadOnly().use { it.description.substringAfter("MySQL ").substringBefore(" auf") }
        val missingFile = Files.createTempDirectory("crewbot-none").resolve("crewbot.db")
        val pg = TestPostgres.newDatabase()
        assertNull(DatabaseMove.copyIfNeeded(pg, missingFile) {
            Database.mysql("localhost:${TestMariaDb.port}", mysqlName, "root", "", migrate = false)
        })
        pg.close()
    }

    @Test
    fun emptySourceIsNotCopied() {
        val file = Files.createTempDirectory("crewbot-empty").resolve("crewbot.db")
        Database.open(file).close()
        val pg = TestPostgres.newDatabase()
        assertNull(DatabaseMove.copyIfNeeded(pg, file))
        pg.close()
    }
}
