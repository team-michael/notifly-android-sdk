package tech.notifly.push.interfaces

import android.net.Uri

/** Handles the destination of a tapped Notifly push notification on the main thread. */
fun interface IPushClickURLHandler {
    /** Returns true if the app accepts the URL, or false to let Notifly open it. */
    fun handleURL(
        url: Uri,
        notification: IPushNotification,
    ): Boolean
}
