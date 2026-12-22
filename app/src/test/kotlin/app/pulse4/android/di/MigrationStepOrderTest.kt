package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sync.Wire
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** G-12: kroky závislé na přemapování identit běží až po něm, ne po jeho selhání. */
class MigrationStepOrderTest {
    private val selfPub = Base64.getEncoder().encodeToString(ByteArray(64) { (it * 3 + 1).toByte() })
    private val parentPub = Base64.getEncoder().encodeToString(ByteArray(64) { (it * 5 + 2).toByte() })

    @Test
    fun `a failed identity remap does not let the consent step record an upgraded child as ADULT`(): Unit = withJdbcRoomDb { db ->
        val settings = Settings(db)
        val (selfLxmf, selfLegacy) = ServiceMigrations.deriveDeliveryHashes(selfPub)
        val (parentLxmf, parentLegacy) = ServiceMigrations.deriveDeliveryHashes(parentPub)
        // Telefon dítěte před změnou identity na LXMF: kontakt rodiče a ověřená vazba pod starými id.
        db.contacts().upsert(ContactRow(parentLegacy, "Rodič", parentPub, "fp", 1L))
        val link = FamilyLink(
            id = "link-1", parentId = parentLegacy, childId = selfLegacy, status = FamilyLinkStatus.VERIFIED,
            childAgeProfile = AgeProfile.MINOR, createdAtMs = 1L, verifiedAtMs = 2L,
        )
        db.familyLinks().upsert(
            FamilyLinkRow(link.id, link.parentId, link.childId, link.status.name, link.version, Wire.json.encodeToString(FamilyLink.serializer(), link)),
        )

        // Start 1 po aktualizaci: přemapování identit selže (plné úložiště), závislé kroky se odloží.
        val identityOk = ServiceMigrations.runMigrationStep(db, settings, "identity") { error("database or disk is full") }
        assertFalse(identityOk)
        assertFalse(ServiceMigrations.runIdentityDependentSteps(db, settings, selfLxmf))
        assertFalse(settings.ageProfileManager.hasRecord(), "nothing is recorded before the remap")

        // Start 2: přemapování projde a závislé kroky vidí vazbu už pod novým id.
        ServiceMigrations.runMigrationStep(db, settings, "identity") { ServiceMigrations.migrateLegacyPulseIdentities(db, settings, selfPub) }
        assertTrue(ServiceMigrations.runIdentityDependentSteps(db, settings, selfLxmf))

        val remapped = db.familyLinks().allNow().single()
        assertEquals(selfLxmf to parentLxmf, remapped.childId to remapped.parentId)
        assertEquals(AgeState.MINOR, settings.ageProfileManager.current().state)
        assertTrue(settings.acceptWeightFromParent, "a verified child link defaults weight sharing from the parent to on")
    }

    @Test
    fun `pending control messages are re-emitted only after the identity remap and then under the new address`(): Unit =
        withJdbcRoomDb { db ->
            val settings = Settings(db)
            val (selfLxmf, selfLegacy) = ServiceMigrations.deriveDeliveryHashes(selfPub)
            val (parentLxmf, parentLegacy) = ServiceMigrations.deriveDeliveryHashes(parentPub)
            db.contacts().upsert(ContactRow(parentLegacy, "Rodič", parentPub, "fp", 1L))
            // Žádost o vazbu, kterou poslalo toto zařízení ještě pod starou adresou; její zpráva se zrušila.
            val link = FamilyLink(
                id = "link-pending", parentId = parentLegacy, childId = selfLegacy, status = FamilyLinkStatus.PENDING,
                childAgeProfile = AgeProfile.MINOR, createdAtMs = 1L, initiatorId = selfLegacy,
            )
            db.familyLinks().upsert(
                FamilyLinkRow(link.id, link.parentId, link.childId, link.status.name, link.version, Wire.json.encodeToString(FamilyLink.serializer(), link)),
            )
            val emitted = mutableListOf<FamilyLink>()
            val reemit = {
                ServiceMigrations.reemitPendingControlMessages(
                    db = db, selfId = selfLxmf, nowMs = 10L,
                    emitFamilyLinkRequest = { l, _ -> emitted += l },
                    emitAdminHandoverRequest = { _, _, _ -> },
                    broadcastMembershipUpdate = { _, _, _ -> },
                )
                Unit
            }

            // Start 1: přemapování selže; znovuodeslání počká a nezapíše si „hotovo“.
            assertFalse(ServiceMigrations.runMigrationStep(db, settings, "identity") { error("database or disk is full") })
            assertFalse(ServiceMigrations.runReemitAfterRemap(db, settings, reemit))
            assertTrue(emitted.isEmpty())
            assertEquals(null, settings.getRaw("migration.r3_5_reemit_v1"), "the re-emit stays pending for the next start")
            assertTrue(ServiceMigrations.needsDeferredMigration(settings))

            // Start 2: po přemapování najde žádost pod novou adresou a pošle ji rodiči na jeho LXMF adresu.
            ServiceMigrations.runMigrationStep(db, settings, "identity") { ServiceMigrations.migrateLegacyPulseIdentities(db, settings, selfPub) }
            assertTrue(ServiceMigrations.runReemitAfterRemap(db, settings, reemit))
            assertEquals(listOf(selfLxmf to parentLxmf), emitted.map { it.childId to it.parentId })
            assertEquals("1", settings.getRaw("migration.r3_5_reemit_v1"))
        }

    @Test
    fun `dependent steps run once and are not repeated after they finished`(): Unit = withJdbcRoomDb { db ->
        val settings = Settings(db)
        val (selfLxmf, _) = ServiceMigrations.deriveDeliveryHashes(selfPub)
        ServiceMigrations.runMigrationStep(db, settings, "identity") { ServiceMigrations.migrateLegacyPulseIdentities(db, settings, selfPub) }
        assertTrue(ServiceMigrations.runIdentityDependentSteps(db, settings, selfLxmf))
        // Upgradovaná instalace bez vazeb: dospělý (rozhodnutí produktu), druhý průchod záznam nemění.
        val first = settings.ageProfileManager.current()
        assertEquals(AgeState.ADULT, first.state)
        assertTrue(ServiceMigrations.runIdentityDependentSteps(db, settings, selfLxmf))
        assertEquals(first, settings.ageProfileManager.current())
    }
}
