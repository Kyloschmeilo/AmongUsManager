package de.amongusmanager.crewbot

import de.amongusmanager.crewbot.db.Database
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.util.concurrent.atomic.AtomicInteger

/** Ein echter PostgreSQL-Server nur für die Tests (startet einmal, jede Test-Datenbank ist frisch). */
object TestPostgres {
    private val counter = AtomicInteger()

    private val server: EmbeddedPostgres by lazy {
        EmbeddedPostgres.builder().start().also { pg ->
            Runtime.getRuntime().addShutdownHook(Thread { pg.close() })
        }
    }

    val port: Int get() = server.port
    val host: String get() = "localhost:$port"
    const val USER = "postgres"

    /** Legt eine leere Datenbank an und liefert ihren Namen. */
    fun createDatabase(): String {
        val name = "crewbot_test_${counter.incrementAndGet()}"
        server.postgresDatabase.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        return name
    }

    fun newDatabase(): Database = Database.postgres(host, createDatabase(), USER, "")

    /** Neue Test-Datenbank plus Nur-Lese-Verbindungen darauf (Stats-Website). */
    fun newDatabaseWithReader(): Pair<Database, () -> Database> {
        val name = createDatabase()
        return Database.postgres(host, name, USER, "") to { Database.postgres(host, name, USER, "", readOnly = true) }
    }

    /** Neue Test-Datenbank plus beschreibbare Verbindungen ohne Migration (Stats-Website → Auftrags-Tabelle). */
    fun newDatabaseWithWriter(): Pair<Database, () -> Database> {
        val name = createDatabase()
        return Database.postgres(host, name, USER, "") to { Database.postgres(host, name, USER, "", migrate = false) }
    }

    /** Leere Datenbank (ohne Tabellen), nur lesend verbunden. */
    fun emptyReadOnly(): Database = Database.postgres(host, createDatabase(), USER, "", readOnly = true)
}
