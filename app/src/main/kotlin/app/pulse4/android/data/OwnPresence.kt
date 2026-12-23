package app.pulse4.android.data

/**
 * Tenth audit, follow-up to findings 6 and 7: the record of when this phone itself was there. The phone of a
 * circle's admin answers a member's claim by being there, and follows a takeover only when it found the phone away
 * ([app.pulse4.sharing.CircleSuccessionCheck.wasAway]); it tells the two apart by this record.
 *
 * The phone was there whenever it took a message or an acknowledgement (each leaves a receipt), and whenever its
 * exchange reached its server or a phone nearby. The second is noted here, once a day, as a receipt of a kind no
 * message can leave. So the record is kept, pruned and backed up with the receipts, and a phone that is restored
 * from a backup knows when the old one was last there.
 */
object OwnPresence {
    /** The author of the notes. No identity looks like it, so no contact's receipts are mistaken for them. */
    const val AUTHOR = "~there"
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** The day [nowMs] falls on; the notes are kept one a day. */
    fun dayOf(nowMs: Long): Long = nowMs / DAY_MS

    /** Notes that the phone is there at [nowMs]. The first note of a day stays. */
    fun note(db: AppDatabase, nowMs: Long) {
        db.inbox().notePresence(ReceiptRow("$AUTHOR|${dayOf(nowMs)}", "", AUTHOR, nowMs))
    }
}
