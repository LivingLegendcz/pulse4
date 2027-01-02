package app.pulse4.ui

import app.pulse4.sharing.Category
import app.pulse4.sharing.Field

/**
 * Jediný zdroj pro tabulky datových toků a odpovědí formuláře „Bezpečnost údajů“ (Data safety) v
 * `docs/PLAY_DECLARATIONS.md` a pro tabulku sdílitelných polí v zásadách ochrany soukromí (I-06, I-V02).
 * Tabulky v dokumentech jsou generované bloky; [PrivacyDocsConsistencyTest] hlídá, že odpovídají tomuto katalogu a kódu.
 */
internal enum class PlayClass(val label: String) {
    ON_DEVICE("on device: not collected"),
    E2EE("end-to-end encrypted: exempt"),
    USER_INITIATED("user-initiated transfer: exempt"),
    DECLARE("declare"),
    DECIDE("owner decides (conservative answer listed)"),
}

/** Jedna odpověď formuláře pro jeden typ údajů, jak ji vyžaduje daný tok. */
internal data class Declared(
    val dataType: String,
    val collected: Boolean,
    val shared: String,
    val optional: Boolean,
    val purpose: String,
)

/**
 * Jeden tok dat z telefonu. [hosts] jsou jména serverů, která smí být v kódu aplikace natvrdo
 * (shoda i pro subdomény); [policyMentions] musí být doslova v obou jazykových verzích zásad.
 */
internal data class DataFlow(
    val name: String,
    val destination: String,
    val leaves: String,
    val trigger: String,
    val policySection: String,
    val playClass: PlayClass,
    val declared: List<Declared> = emptyList(),
    val hosts: List<String> = emptyList(),
    val policyMentions: List<String> = emptyList(),
)

internal object PrivacyDocsCatalog {
    private const val FUNCTIONALITY = "App functionality"
    private const val EMAIL = "Personal info: Email address"
    private const val DEVICE_IDS = "Device or other IDs"
    private const val DIAGNOSTICS = "App info and performance: Diagnostics"
    private const val NOT_SHARED = "no"

    val flows: List<DataFlow> = listOf(
        DataFlow(
            name = "Garmin Personal API",
            destination = "Garmin (the user's own account)",
            leaves = "the user's API key, request metadata, IP address",
            trigger = "user connects Garmin; off by default",
            policySection = "5.1",
            playClass = PlayClass.USER_INITIATED,
            hosts = listOf("personal.connectapi.garmin.com"),
            policyMentions = listOf("personal.connectapi.garmin.com"),
        ),
        DataFlow(
            name = "Garmin Connect sign-in (unofficial) and workout export",
            destination = "Garmin (the user's own account)",
            leaves = "e-mail, password, one-time code, tokens; a workout the user chooses to export; name, type, note, effort, feel and length of an activity the user edits; weigh-ins and body composition from Withings, when the user turns their sending on; original FIT files read from the Garmin watch (activities with GPS route, daily heart rate, steps, stress, sleep, HRV, serial number of the watch), when the user turns their sending on",
            trigger = "user signs in, exports, saves an edit or turns weigh-in or watch data sending on; off by default",
            policySection = "5.1",
            playClass = PlayClass.DECIDE,
            declared = listOf(Declared(EMAIL, collected = true, shared = "exempt (user-initiated)", optional = true, purpose = FUNCTIONALITY)),
            hosts = listOf("sso.garmin.com", "diauth.garmin.com", "connectapi.garmin.com"),
            policyMentions = listOf("sso.garmin.com", "diauth.garmin.com", "connectapi.garmin.com"),
        ),
        DataFlow(
            name = "Withings web sign-in (unofficial)",
            destination = "Withings (the user's own account)",
            leaves = "e-mail, password (also in the background if the user turned on \"remember password\"), session cookies",
            trigger = "user signs in; off by default",
            policySection = "5.2",
            playClass = PlayClass.DECIDE,
            declared = listOf(Declared(EMAIL, collected = true, shared = "exempt (user-initiated)", optional = true, purpose = FUNCTIONALITY)),
            hosts = listOf("account.withings.com", "scalews.withings.com", "app.withings.com"),
            policyMentions = listOf("account.withings.com", "scalews.withings.com", "app.withings.com"),
        ),
        DataFlow(
            name = "COROS account (official interface, browser sign-in)",
            destination = "COROS (the user's own account)",
            leaves = "access tokens; a workout the user chooses to send to the COROS calendar; the password is typed on the COROS page, not in the app",
            trigger = "user connects the account; off by default",
            policySection = "5.2a",
            playClass = PlayClass.USER_INITIATED,
            hosts = listOf("mcp.coros.com"),
            policyMentions = listOf("coros.com"),
        ),
        DataFlow(
            name = "Online map tiles",
            destination = "OpenStreetMap by default, or the source the user chose (OpenFreeMap, OpenTopoMap, CyclOSM, Esri with the user's own key or a custom address)",
            leaves = "IP address and tile coordinates around the user's routes (a whole fixed square of about 50 km when an OpenFreeMap area is downloaded; nothing for routes in stored areas); for Esri also the user's API key",
            trigger = "an adult opens a route; OpenStreetMap is the default, explained under the map, and can be changed or turned off; off by default for minors",
            policySection = "5.4",
            playClass = PlayClass.DECLARE,
            declared = listOf(
                Declared(
                    "Location: Approximate location",
                    collected = true,
                    shared = "yes",
                    optional = true,
                    purpose = FUNCTIONALITY,
                ),
            ),
            hosts = listOf("tile.openstreetmap.org", "tiles.openfreemap.org", "tile.opentopomap.org", "tile-cyclosm.openstreetmap.fr", "ibasemaps-api.arcgis.com"),
            policyMentions = listOf("tile.openstreetmap.org", "tiles.openfreemap.org", "tile.opentopomap.org", "tile-cyclosm.openstreetmap.fr", "ibasemaps-api.arcgis.com"),
        ),
        DataFlow(
            name = "Reticulum gateway and propagation node",
            destination = "a node the user chose (scanned, picked from a directory or typed); none preconfigured or listed in the app",
            leaves = "IP address, the installation's pseudonymous address and public key, timing and size; contents end-to-end encrypted",
            trigger = "user picks a gateway while pairing the first contact, in Circles or in Settings; off by default",
            policySection = "5.5",
            playClass = PlayClass.DECLARE,
            declared = listOf(Declared(DEVICE_IDS, collected = true, shared = "yes", optional = true, purpose = FUNCTIONALITY)),
        ),
        DataFlow(
            name = "Reticulum gateway directory",
            destination = "directory.rns.recipes (run by the Reticulum community)",
            leaves = "IP address and time of the request",
            trigger = "user taps \"Find a server\"; never on its own",
            policySection = "5.5",
            playClass = PlayClass.USER_INITIATED,
            hosts = listOf("directory.rns.recipes"),
            policyMentions = listOf("directory.rns.recipes"),
        ),
        DataFlow(
            name = "Local network (listening port, mDNS)",
            destination = "devices on the same Wi-Fi",
            leaves = "a random per-session service name and a port",
            trigger = "whenever the network layer runs; advert skipped in manual mode",
            policySection = "5.5",
            playClass = PlayClass.ON_DEVICE,
            policyMentions = listOf("_pulse4._tcp"),
        ),
        DataFlow(
            name = "Peer-to-peer shares, plans, guardian consent",
            destination = "contacts and circles the user chose",
            leaves = "the granted fields, activity tracks, plans, one-tap praise for a shared activity (its identifier only, no text), " +
                "consent messages, signed key changes, guardian replacement " +
                "and coming-of-age notices (no date of birth); to circle members also the members' public keys and pairing names " +
                "and the signed history of the circle's admins (their identifiers and public keys)",
            trigger = "user creates a share grant; off by default; a minor needs a guardian's approval",
            policySection = "5.5, 6, 8",
            playClass = PlayClass.E2EE,
        ),
        DataFlow(
            name = "Bluetooth handover between two phones",
            destination = "a paired contact's phone nearby; a random session number is visible to devices in range",
            leaves = "the same end-to-end encrypted messages as peer-to-peer shares; a random number that changes every time",
            trigger = "both users open the handover screen; never in the background",
            policySection = "5.3b",
            playClass = PlayClass.E2EE,
        ),
        DataFlow(
            name = "Supported message types between contacts",
            destination = "every contact, including contacts the user shares nothing with",
            leaves = "the protocol version and the list of message types this app version understands (the same for every user of that version)",
            trigger = "a contact is added, or the list changes (usually after an app update)",
            policySection = "5.5",
            playClass = PlayClass.E2EE,
            policyMentions = listOf("peer.capabilities"),
        ),
        DataFlow(
            name = "Diagnostics ZIP",
            destination = "whoever the user sends it to (meant for the developer)",
            leaves = "device and app info, decrypted watch Bluetooth log, app log, optionally raw FIT files (health data, GPS tracks)",
            trigger = "user builds and shares it after a consent dialog",
            policySection = "5.8",
            playClass = PlayClass.DECIDE,
            declared = listOf(
                Declared("Health and fitness: Health info", collected = true, shared = NOT_SHARED, optional = true, purpose = FUNCTIONALITY),
                Declared("Health and fitness: Fitness info", collected = true, shared = NOT_SHARED, optional = true, purpose = FUNCTIONALITY),
                Declared("Location: Precise location", collected = true, shared = NOT_SHARED, optional = true, purpose = FUNCTIONALITY),
                Declared(DIAGNOSTICS, collected = true, shared = NOT_SHARED, optional = true, purpose = FUNCTIONALITY),
            ),
        ),
        DataFlow(
            name = "Encrypted backup file",
            destination = "a location the user picks in the system file picker",
            leaves = "an archive encrypted with the user's passphrase; optionally the identity (private key, contacts, sharing, " +
                "family links, approvals, data received from others), never the date of birth",
            trigger = "user exports a backup",
            policySection = "9",
            playClass = PlayClass.USER_INITIATED,
        ),
        DataFlow(
            name = "QR code scanner (camera)",
            destination = "stays on the phone",
            leaves = "nothing: camera frames are decoded in memory (CameraX, ZXing) and discarded",
            trigger = "user taps the scanner to pair a contact or add a Reticulum node; camera permission asked then",
            policySection = "5.6, 13",
            playClass = PlayClass.ON_DEVICE,
            policyMentions = listOf("ZXing", "CameraX"),
        ),
        DataFlow(
            name = "Pairing hello",
            destination = "a contact the user added (from its QR code or by accepting its pairing request)",
            leaves = "the user's display name and public key and, when the contact was added from its code, the invitation taken from that code",
            trigger = "user adds a contact",
            policySection = "5.5",
            playClass = PlayClass.E2EE,
        ),
        DataFlow(
            name = "Google Play in-app update",
            destination = "Google Play",
            leaves = "device metadata, app version",
            trigger = "every time the app is opened or returned to",
            policySection = "5.6",
            playClass = PlayClass.DECIDE,
            declared = listOf(Declared(DIAGNOSTICS, collected = true, shared = NOT_SHARED, optional = false, purpose = FUNCTIONALITY)),
        ),
        DataFlow(
            name = "Health Connect, Bluetooth watch (Garmin, Withings, Polar, Suunto) and heart-rate strap",
            destination = "stays on the phone",
            leaves = "nothing",
            trigger = "user connects the source",
            policySection = "5.1, 5.2, 5.3, 5.3a, 5.3c",
            playClass = PlayClass.ON_DEVICE,
        ),
        DataFlow(
            name = "Links opened in the browser",
            destination = "the linked website, in the user's browser",
            leaves = "nothing from the app; the browser makes the request",
            trigger = "user taps a link (privacy policy, map copyright, Garmin developer page, Reticulum directories, Health Connect in Play)",
            policySection = "-",
            playClass = PlayClass.ON_DEVICE,
            hosts = listOf(
                "github.com", "www.openstreetmap.org", "opentopomap.org", "www.cyclosm.org", "www.esri.com", "location.arcgis.com",
                "developer.garmin.com",
                "directory.rns.recipes", "play.google.com",
            ),
        ),
    )

    /** Jména, která nejsou síťovým cílem (jmenné prostory XML). */
    val ignoredHosts = setOf("schemas.android.com", "www.w3.org")

    /** Anglické názvy polí pro anglickou verzi zásad; české bere tabulka z [Labels]. */
    val fieldNamesEn: Map<Field, String> = mapOf(
        Field.SLEEP_DURATION to "Sleep: duration", Field.SLEEP_SCORE to "Sleep: score", Field.SLEEP_STAGES to "Sleep: stages",
        Field.BB_LAST to "Body Battery: day maximum", Field.BB_MIN_MAX to "Body Battery: min/max", Field.BB_SERIES to "Body Battery: series",
        Field.HR_DAILY to "Heart rate: resting heart rate", Field.HR_SERIES to "Heart rate: detailed series",
        Field.HRV_DAILY to "HRV: daily summary", Field.HRV_SERIES to "HRV: detailed series",
        Field.ACT_SUMMARY to "Activity: summary", Field.ACT_CHARTS to "Activity: selected charts", Field.ACT_ROUTE to "Activity: route",
        Field.ACT_FULL_RECORD to "Activity: full record", Field.ACT_EXACT_TIME to "Activity: exact time",
        Field.WEIGHT to "Weight (off by default)", Field.BODY_FAT to "Body fat (off by default)",
        Field.STEPS_DAILY to "Steps: daily count",
    )

    fun flowsTable(): String = buildString {
        appendLine("| Flow | Destination | What leaves the phone | Trigger and default | Policy section | Data safety treatment |")
        appendLine("|---|---|---|---|---|---|")
        flows.forEach { f ->
            appendLine("| ${f.name} | ${f.destination} | ${f.leaves} | ${f.trigger} | ${f.policySection} | ${f.playClass.label} |")
        }
    }.trimEnd()

    fun answersTable(): String = buildString {
        appendLine("| Data type | Collected | Shared | Optional | Purpose | Because of | Status |")
        appendLine("|---|---|---|---|---|---|---|")
        val rows = flows.flatMap { f -> f.declared.map { f to it } }.groupBy { it.second.dataType }
        rows.forEach { (type, uses) ->
            val firm = uses.any { it.first.playClass == PlayClass.DECLARE }
            appendLine(
                listOf(
                    type,
                    if (uses.any { it.second.collected }) "yes" else "no",
                    if (uses.map { it.second.shared }.distinct().size == 1) {
                        uses.first().second.shared
                    } else {
                        uses.joinToString("; ") { "${it.second.shared} (${it.first.name})" }
                    },
                    if (uses.all { it.second.optional }) "yes" else "no",
                    uses.map { it.second.purpose }.distinct().joinToString(", "),
                    uses.joinToString("; ") { it.first.name },
                    if (firm) "declare" else "owner decides; conservative answer shown",
                ).joinToString(" | ", prefix = "| ", postfix = " |"),
            )
        }
    }.trimEnd()

    /**
     * Tabulka sdílitelných polí. [produced] jsou pole, která sestavení dne skutečně vyplní; u aktivit
     * (jiný stavitel) se stav netestuje a sloupec to říká.
     */
    fun shareFieldsTable(czech: Boolean, produced: Set<Field>): String = buildString {
        if (czech) {
            appendLine("| Pole na obrazovce sdílení | Posílá se v této verzi? |")
        } else {
            appendLine("| Field in the sharing screen | Sent in this version? |")
        }
        appendLine("|---|---|")
        Field.entries.forEach { f ->
            val name = if (czech) Labels.field(f) else fieldNamesEn.getValue(f)
            val state = when {
                f.category == Category.ACTIVITY -> if (czech) "ano, podle zvolené úrovně detailu aktivit" else "yes, according to the chosen activity detail level"
                f in produced -> if (czech) "ano" else "yes"
                else -> if (czech) "**ne** (pole zatím nic neposílá)" else "**no** (the field currently sends nothing)"
            }
            appendLine("| $name | $state |")
        }
    }.trimEnd()
}
