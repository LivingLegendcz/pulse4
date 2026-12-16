package app.pulse4.android.notify

import app.pulse4.ui.IncomingRequest

/** Oznámení, která by telefon ukázal: vystavení a zrušení bez Androidu (H2-03). */
internal class RecordingPoster : IncomingRequestNotifier.Poster {
    /** Oznámení, která jsou právě vidět, podle značky. */
    val visible = LinkedHashMap<String, IncomingRequest>()

    /** Všechna vystavení (i opakovaná) v pořadí. */
    val posted = mutableListOf<String>()

    /** `false` = uživatel oznámení nepovolil (systém je nepřijme). */
    var allowed = true

    override fun post(request: IncomingRequest): Boolean {
        if (!allowed) return false
        visible[request.tag] = request
        posted += request.tag
        return true
    }

    override fun cancel(tag: String) {
        visible.remove(tag)
    }
}
