package dev.swiftgeek.pcs

import android.app.AlertDialog
import android.content.DialogInterface
import android.os.Message
import android.widget.EditText

/** Compatibility property for the single-line TextView setting used by the activity. */
var EditText.singleLine: Boolean
    get() = maxLines == 1
    set(value) {
        setSingleLine(value)
    }

/**
 * AlertDialog exposes a Message-based setButton overload on this compile SDK, but
 * not the listener overload used by MainActivity. Preserve the listener behavior
 * while wiring it to the button once the dialog has been shown.
 */
fun AlertDialog.setButton(
    which: Int,
    text: CharSequence,
    listener: (DialogInterface, Int) -> Unit,
    message: Message?
) {
    setButton(which, text, message)
    setOnShowListener {
        getButton(which).setOnClickListener {
            listener(this, which)
            dismiss()
        }
    }
}
