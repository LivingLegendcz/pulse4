package app.pulse4.android.ui

import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.ContactRow
import app.pulse4.sync.Pairing

/**
 * Review H2-V01: [contacts] plus the circle members whose key an admin passed on, for showing names and data in a
 * circle. Such a member is shown under the name it paired with the admin with; it never becomes a contact (the
 * contact list, new circles and family links keep using the real contacts).
 */
internal fun withPassedOnMembers(contacts: List<ContactRow>, passedOn: Collection<CircleMemberKey>): List<ContactRow> {
    val known = contacts.mapTo(HashSet()) { it.identity }
    return contacts + passedOn.filter { it.identity !in known }.map { k ->
        ContactRow(
            identity = k.identity,
            displayName = k.name.ifBlank { k.identity.take(NAME_FALLBACK_CHARS) },
            publicKeyB64 = k.publicKeyB64,
            fingerprint = Pairing.fingerprint(k.publicKeyB64),
            verifiedAtMs = 0L,
        )
    }
}

private const val NAME_FALLBACK_CHARS = 8
