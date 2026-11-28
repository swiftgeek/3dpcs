package dev.swiftgeek.pcs

import android.app.AlertDialog
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import android.widget.EditText

/**
 * Compatibility helpers for compiling the Android UI source with standalone kotlinc,
 * which does not expose Android's Java bean properties the same way as Gradle does.
 */
var EditText.singleLine: Boolean
    get() = false
    set(value) {
        setSingleLine(value)
    }

/**
 * The standalone Android SDK stubs expose the Message overload of setButton, but
 * not the listener overload used by the activity. Route the click through a main
 * thread Handler so AlertDialog can install the requested button before it shows.
 */
fun AlertDialog.setButton(
    whichButton: Int,
    text: CharSequence,
    listener: DialogInterface.OnClickListener,
    compatibility: Any?
) {
    val callback = Handler(Looper.getMainLooper()) { message ->
        if (message.what == whichButton) {
            listener.onClick(this, whichButton)
        }
        true
    }
    setButton(whichButton, text, callback.obtainMessage(whichButton))
}
