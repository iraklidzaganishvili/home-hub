package com.ikohub

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * A tap outside the app that asks for a tab and nothing in it: a group of notifications, the usage widget. Without it the
 * app opens on [StartTab], whatever the tap was about.
 */
internal object OpenTab {
    const val ACTION = "com.ikohub.OPEN_TAB"

    /** The frame goes there and clears it. */
    val request = MutableStateFlow<HubTab?>(null)

    /** The data URI keeps each tab's PendingIntent its own. */
    fun intent(context: Context, tab: HubTab): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(context, MainActivity::class.java).setAction(ACTION).setData(Uri.parse("ikohub://tab/${tab.name}"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun of(intent: Intent): HubTab? = HubTab.entries.find { it.name == intent.data?.lastPathSegment }
}
