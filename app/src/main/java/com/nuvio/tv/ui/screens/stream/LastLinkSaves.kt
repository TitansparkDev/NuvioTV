package com.nuvio.tv.ui.screens.stream

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Saves of the last played link, in an application-scoped coroutine: the player opens without
 * waiting for them, and the stream screen being popped under it does not cancel them.
 */
internal object LastLinkSaves {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, error ->
                Log.w("LastLinkSaves", "Could not save the last link: ${error.javaClass.simpleName}")
            }
    )

    /** One whole save at a time, so a resolved link is still written after the one it replaces. */
    private val inOrder = Mutex()

    fun launch(save: suspend CoroutineScope.() -> Unit): Job =
        // Undispatched: each save takes its place in the lock's queue before this returns.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            inOrder.withLock { save() }
        }
}
