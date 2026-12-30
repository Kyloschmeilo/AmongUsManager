# Among Us Manager 2

Discord-Bot (**Kotlin**, JDA 6, SQLite, PostgreSQL oder MySQL) für unseren Among-Us- und Gaming-Server: Level & XP, Wettbüro,
Rollenwünsche, Events mit Anwesenheit, Voice-Steuerung mit Worker-Bots, Minecraft-Kopplung und die automatische
Auswertung der **CrewStats-Mod** ([eigenes Repo](https://github.com/Kyloschmeilo/CrewStats)).

Bis Oktober 2026 war der Bot in Python geschrieben – der letzte Stand liegt im Git-Tag `python-final`.

## Starten

1. **Java 17 oder neuer** installieren (zum Bauen ein JDK 17+).
2. `.env.example` nach `.env` kopieren und die Tokens eintragen
   (`DISCORD_TOKEN`, optional `WORKER_TOKENS` kommagetrennt). **`.env` niemals hochladen.**
3. Starten:
   - IntelliJ: Run-Config **„Bot starten“** (Gradle-Task `run`)
   - oder im Terminal: `gradlew run`
   - oder als fertiges JAR: `gradlew shadowJar`, dann `java -jar build/libs/AmongUsManager.jar`

Alle Discord-IDs (Channels, Rollen) und Spielregeln stehen in
`src/main/kotlin/de/amongusmanager/crewbot/Config.kt`.

## Daten

Standard ist die SQLite-Datei `data/crewbot.db` (wird beim ersten Start angelegt).
Stattdessen eine **PostgreSQL-Datenbank** – in der `.env` eintragen:

```
DB_TYPE=postgres
DB_HOST=mein-server:5432
DB_NAME=crewbot
DB_USER=crewbot
DB_PASSWORD=…
```

Mit `DB_TYPE=mysql` (Standard, wenn `DB_TYPE` fehlt und der Port nicht 5432 ist) geht weiter auch
**MySQL/MariaDB**, z.B. die Datenbank des Pelican-Panels unter „Datenbanken“.

Beim ersten Start mit einer leeren Datenbank übernimmt der Bot automatisch die vorhandenen Daten:
aus der alten Datenbank, wenn `OLD_DB_TYPE`, `OLD_DB_HOST`, `OLD_DB_NAME`, `OLD_DB_USER`, `OLD_DB_PASSWORD`
gesetzt sind (z.B. MySQL des Panels → PostgreSQL), sonst aus einer bestehenden `data/crewbot.db`, sonst aus
den JSON-Dateien des alten Python-Bots. Die Quelle bleibt unverändert als Backup. Die Stats-Website braucht
dieselben `DB_*`-Zeilen wie der Bot.

## Aufbau (`src/main/kotlin/de/amongusmanager/crewbot/`)

| Ordner | Inhalt |
|---|---|
| `core/` | Bot-Klasse (Discord-Verbindung, Ereignisse), Slash-Command-Framework, Hilfen |
| `db/` | Datenbank, Tabellen (`Schema.kt`) und Import der alten JSON-Dateien |
| `services/` | Logik ohne UI: Level, Wetten, Events, Auto-Mute, Mod-Runden, … |
| `ui/` | Embeds, Buttons und Menüs (`ui/views/`) |
| `content/` | Texte & Daten: Rollen, Maps, Erfolge, Einstellungsnamen |
| `modules/` | Slash-Commands nach Bereich (erscheinen automatisch in `/hilfe`) |

## Tests

`gradlew test` – vergleicht Logik, Embeds, Befehle und den Datenimport mit Referenzdaten, die
mit dem originalen Python-Bot erzeugt wurden (`src/test/resources/golden`, Generator in `tools/golden`),
jeweils mit SQLite und mit einem echten MariaDB-Server (wird für die Tests automatisch gestartet).

Mehr Details (Entscheidungen, Mod-Schnittstelle, Deploy) in [`CLAUDE.md`](CLAUDE.md).

## Deploy (Pelican-Panel)

Das Panel braucht einen **Java-Egg** (Java 17+), Startbefehl `java -jar AmongUsManager.jar`.
`AmongUsManager.jar` und `.env` (ggf. mit den `DB_…`-Werten) hochladen und den Bot neu starten.
`data/` auf dem Server **nicht** überschreiben – dort liegen die echten Spielerdaten.
