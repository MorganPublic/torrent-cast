package app.torrentcast.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import app.torrentcast.media.PickedFile

/** What the screen itself remembers (across a turn of the device, a resized window): the box, the pane shown. */
class MainViewModel : ViewModel() {
    /** The link in the "Send to the TV" box. */
    var link by mutableStateOf("")

    /** The file in the box instead, when one was chosen. */
    var file by mutableStateOf<PickedFile?>(null)

    var tab by mutableStateOf(Tab.CAST)

    /** Both panes are on the screen at once. */
    var wide by mutableStateOf(false)

    /** A text box of the screen has the cursor: keys are for it. */
    var typing by mutableStateOf(false)

    /** The device has keys (a Chromebook, a tablet in its keyboard cover). */
    var hasKeyboard by mutableStateOf(false)

    /** With keys: arrows, Enter and the rest go to the TV. */
    var keyboardSteers by mutableStateOf(true)
}
