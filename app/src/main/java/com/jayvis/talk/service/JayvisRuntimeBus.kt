package com.jayvis.talk.service

import android.os.Handler
import android.os.Looper
import com.jayvis.talk.core.AssistantState
import com.jayvis.talk.core.DayReminder
import java.util.concurrent.CopyOnWriteArraySet

data class AssistantUiSnapshot(
    val state: AssistantState = AssistantState.IDLE,
    val statusText: String = "Ready for you, Jaya",
    val lastUserText: String = "",
    val lastJayvisText: String = "",
    val activeReminder: DayReminder? = null,
    val todayReminders: List<DayReminder> = emptyList(),
    val serviceRunning: Boolean = false,
    val lastError: String = ""
)

object JayvisRuntimeBus {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(AssistantUiSnapshot) -> Unit>()

    @Volatile
    var snapshot: AssistantUiSnapshot = AssistantUiSnapshot()
        private set

    fun addListener(listener: (AssistantUiSnapshot) -> Unit) {
        listeners.add(listener)
        mainHandler.post { listener(snapshot) }
    }

    fun removeListener(listener: (AssistantUiSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun update(transform: (AssistantUiSnapshot) -> AssistantUiSnapshot) {
        val next = transform(snapshot)
        snapshot = next
        mainHandler.post {
            for (l in listeners) l(next)
        }
    }

    fun notifyRemindersUpdated(reminders: List<DayReminder>) {
        update { it.copy(todayReminders = reminders) }
    }
}
