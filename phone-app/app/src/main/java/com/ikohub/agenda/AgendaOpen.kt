package com.ikohub.agenda

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ikohub.HubConfig
import kotlinx.coroutines.flow.MutableStateFlow

/** What a tap outside the app asked the Agenda tab for: an item, the Add sheet, or (neither) just the tab. */
internal data class AgendaOpen(val id: String?, val add: Boolean) {
    companion object {
        /** The frame goes to the tab, the tab takes it from here and clears it. */
        val request = MutableStateFlow<AgendaOpen?>(null)

        /** Another number after every such tap, also one for just the tab, which the frame clears before the tab can see it. */
        var tap by mutableLongStateOf(0)
            private set

        fun from(intent: Intent): AgendaOpen {
            tap = System.nanoTime()
            return AgendaOpen(intent.getStringExtra(AgendaNotify.ID)?.takeIf { it.isNotBlank() }, intent.getBooleanExtra(AgendaNotify.ADD, false))
        }
    }
}

@Composable
internal fun AgendaTab(config: HubConfig, foreground: Boolean) {
    val open by AgendaOpen.request.collectAsStateWithLifecycle()
    AgendaScreen(config, foreground, open?.id, open?.add == true, AgendaOpen.tap) { AgendaOpen.request.value = null }
}
