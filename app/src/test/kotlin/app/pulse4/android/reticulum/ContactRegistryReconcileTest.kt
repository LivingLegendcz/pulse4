package app.pulse4.android.reticulum

import app.pulse4.android.di.CircleBridgeWorld
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Sixth audit, finding 36: a pump or an incoming message that read the contact list just before a contact was
 * deleted registered the contact's key in the bridge again, after the deletion had dropped it. Registration only
 * ever added, so the removed contact stayed known to the bridge until the app was restarted: it could still be
 * recognised on the same Wi-Fi and got delivery acknowledgements.
 */
class ContactRegistryReconcileTest : CircleBridgeWorld() {
    @Test
    fun `a contact deleted while its key was being registered does not stay in the bridge`() {
        val me = Device("ja", 1); val other = Device("jiny", 61)
        me.scanQrOf(other)
        me.transport.ensureContactsRegistered()
        assertTrue(me.bridge.hasRegisteredContacts(), "precondition")

        // deleteContact: the row goes and the key leaves the bridge ...
        me.db.contacts().delete(other.id)
        me.bridge.removeContact(other.id)
        // ... while a pump that read the contacts before the deletion registers the key again.
        me.bridge.addContact(other.info.publicKeyB64)
        assertTrue(me.bridge.hasRegisteredContacts(), "precondition: the race put the key back")

        // The next pump or message puts it right.
        me.transport.ensureContactsRegistered()
        assertFalse(me.bridge.hasRegisteredContacts())
    }

    @Test
    fun `a key the pairing dialog has just registered is not dropped before its contact row is written`() {
        val me = Device("ja", 1); val other = Device("jiny", 61)
        // The dialog registers the key first (to check the address in the code) and writes the row after.
        me.bridge.addContact(other.info.publicKeyB64)
        me.transport.ensureContactsRegistered()
        assertTrue(me.bridge.hasRegisteredContacts(), "a pump in between must not take the new key away")
        me.db.contacts().upsert(other.contactRow())
        me.transport.ensureContactsRegistered()
        assertTrue(me.bridge.hasRegisteredContacts())
    }
}
