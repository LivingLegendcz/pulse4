@file:Suppress("MatchingDeclarationName") // the file is about the list of circle members; the words are its helper

package app.pulse4.android.ui

import android.content.res.Resources
import app.pulse4.android.R
import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.ContactRow
import app.pulse4.sync.Pairing
import app.pulse4.ui.GivenNames

/**
 * The words around a name an admin passed on: [marked] says where the name comes from, [withAddress] also shows the
 * start of the member's address (for a name that reads like somebody else's).
 */
internal class PassedOnWords(val marked: (name: String) -> String, val withAddress: (name: String, shortId: String) -> String) {
    companion object {
        fun of(resources: Resources) = PassedOnWords(
            marked = { resources.getString(R.string.plans_person_circle_member, it) },
            withAddress = { name, id -> resources.getString(R.string.circles_member_passed_on_with_address, name, id) },
        )
    }
}

/**
 * Review H2-V01: [contacts] plus the circle members whose key an admin passed on, for showing names and data in a
 * circle. Such a member never becomes a contact (the contact list, new circles and family links keep using the real
 * contacts).
 *
 * Ninth audit (39): the name of such a member came with the admin's message; the member chose it when it paired with
 * the admin, or the admin wrote it. It used to be shown exactly like a contact's name, so a stranger could stand in
 * the circle under the name of somebody the user trusts. It is always shown with the note where it comes from, as
 * one line, and with the start of the address when it reads like the name of an own contact or of another such
 * member ([GivenNames]).
 */
internal fun withPassedOnMembers(contacts: List<ContactRow>, passedOn: Collection<CircleMemberKey>, words: PassedOnWords): List<ContactRow> {
    val own = contacts.associate { it.identity to it.displayName }
    val others = passedOn.filter { it.identity !in own }
    val labels = others.associate { it.identity to GivenNames.label(it.identity, own, it.name) }
    return contacts + others.map { k ->
        val shown = when (val l = labels.getValue(k.identity)) {
            is GivenNames.Given -> {
                val twin = labels.values.any { it is GivenNames.Given && it.id != l.id && GivenNames.sameLooking(it.name, l.name) }
                if (l.lookalike || twin) words.withAddress(l.name, l.shortId) else words.marked(l.name)
            }
            else -> GivenNames.shortId(k.identity)
        }
        ContactRow(
            identity = k.identity,
            displayName = shown,
            publicKeyB64 = k.publicKeyB64,
            fingerprint = Pairing.fingerprint(k.publicKeyB64),
            verifiedAtMs = 0L,
        )
    }
}
