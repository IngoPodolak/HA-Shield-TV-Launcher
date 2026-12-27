package de.ingo.tvhome

import android.app.Activity
import android.os.Bundle

/**
 * Wird von Android geöffnet, wenn die Mikrofontaste den Sprachassistenten ruft und der Launcher als Assistent
 * eingetragen ist. Startet ein Gespräch mit dem Avatar (oder beendet es) und schließt sich sofort wieder.
 */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HaService.invite?.invoke()
        val no = AvatarOverlay.talk(this)
        if (no.isNotEmpty()) Overlay.showMessage(this, "Avatar", no, null, 8)
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
