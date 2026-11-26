/* Attaches the active editor's context and reports verified edits for BiBi Pro. */
package com.kingzcheung.xime.bibi

import android.os.RemoteException
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class BiBiEditorLink(private val scope: CoroutineScope) {
    @Volatile private var generation = 0L
    private var observation: Observation? = null

    fun target(connection: InputConnection, info: EditorInfo): Target? {
        if (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return null
        return Target(connection, info.inputType, info.imeOptions, generation)
    }

    fun onEditorChanged() {
        settle("finish_input")
        generation++
    }

    fun onEditorAction() = settle("editor_action")

    fun onSelectionChanged() {
        observation?.updates?.trySend(Unit)
    }

    fun settle(reason: String) {
        val active = observation ?: return
        observation = null
        active.job?.cancel()
        val edited = active.latest
        if (edited.before + edited.after == active.original.before + active.original.after) {
            active.close()
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                active.report(edited, reason)
            } catch (error: RemoteException) {
                Log.w(TAG, "BiBi correction report disconnected", error)
            }
        }.invokeOnCompletion { active.close() }
    }

    inner class Target(
        private val connection: InputConnection,
        val inputType: Int,
        val imeOptions: Int,
        val generation: Long
    ) {
        fun isCurrent(): Boolean = generation == this@BiBiEditorLink.generation

        fun read(): Snapshot? {
            if (!isCurrent()) return null
            val before = connection.getTextBeforeCursor(MAX_CONTEXT_CHARS, 0)?.toString() ?: return null
            val after = connection.getTextAfterCursor(MAX_CONTEXT_CHARS, 0)?.toString() ?: return null
            return Snapshot(before, after).takeIf { isCurrent() }
        }

        fun observe(
            expected: Snapshot,
            report: (Snapshot, String) -> Unit,
            close: () -> Unit
        ): Boolean {
            if (!isCurrent()) return false
            settle("next_session")
            val active = Observation(expected, report, close)
            observation = active
            active.job = scope.launch {
                delay(40L)
                val committed = withContext(Dispatchers.IO) { read() }
                if (committed != expected) {
                    settle("finish_input")
                    return@launch
                }
                withTimeoutOrNull(30_000L) {
                    for (event in active.updates) {
                        val edited = withContext(Dispatchers.IO) { read() }
                        when {
                            edited == null -> settle("finish_input")
                            edited.before.isEmpty() && edited.after.isEmpty() -> settle("cleared")
                            else -> active.latest = edited
                        }
                    }
                }
                settle("timeout")
            }
            return true
        }
    }

    data class Snapshot(val before: String, val after: String)

    private class Observation(
        val original: Snapshot,
        val report: (Snapshot, String) -> Unit,
        val close: () -> Unit
    ) {
        val updates = Channel<Unit>(Channel.CONFLATED)
        var latest = original
        var job: Job? = null
    }

    companion object {
        const val MAX_CONTEXT_CHARS = 1500
        private const val TAG = "BiBiEditorLink"
    }
}
