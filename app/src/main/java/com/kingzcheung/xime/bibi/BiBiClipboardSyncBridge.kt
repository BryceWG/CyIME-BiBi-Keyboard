/* Connects the active IME's system clipboard to BiBi Keyboard's SyncClipboard runtime. */
package com.kingzcheung.xime.bibi

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.kingzcheung.xime.settings.SettingsPreferences
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class BiBiClipboardSyncBridge(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val prefs = SettingsPreferences.getPrefsPublic(app)
    private val clipboard = app.getSystemService(ClipboardManager::class.java)
    private val receivers = BiBiHost.entries.map(::HostReceiver)
    private var visible = false
    private var session: Session? = null
    private var subscription: String? = null
    private var lastRemoteWrite: Pair<String, Long>? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == BiBiLinkPreferences.CLIPBOARD_KEY) refresh()
    }

    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        val host = session?.host ?: return@OnPrimaryClipChangedListener
        val token = subscription ?: return@OnPrimaryClipChangedListener
        val snapshot = readClipboard() ?: return@OnPrimaryClipChangedListener
        val remoteWrite = lastRemoteWrite
        lastRemoteWrite = null
        if (snapshot.first == remoteWrite?.first &&
            remoteWrite != null &&
            SystemClock.elapsedRealtime() - remoteWrite.second < 5_000L
        ) {
            return@OnPrimaryClipChangedListener
        }
        app.sendBroadcast(
            Intent(ACTION_CHANGED).setPackage(host.packageName)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(EXTRA_PROTOCOL, BROADCAST_VERSION)
                .putExtra(EXTRA_TARGET, app.packageName)
                .putExtra(EXTRA_TOKEN, token),
            host.bridgePermission
        )
    }

    fun create() {
        if (!BiBiLinkPreferences.available) return
        val filter = IntentFilter().apply {
            addAction(ACTION_GET)
            addAction(ACTION_SET)
            addAction(ACTION_START_OBSERVING)
            addAction(ACTION_STOP_OBSERVING)
        }
        receivers.forEach {
            ContextCompat.registerReceiver(app, it, filter, it.host.bridgePermission, null, ContextCompat.RECEIVER_EXPORTED)
        }
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        refresh()
    }

    fun windowShown() {
        visible = true
        if (BiBiLinkPreferences.available) refresh()
    }

    fun windowHidden() {
        // An active IME can keep receiving clipboard change events while its window is hidden.
        visible = false
    }

    fun destroy() {
        if (!BiBiLinkPreferences.available) return
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        receivers.forEach(app::unregisterReceiver)
        closeSession()
        updateStatus(BiBiClipboardSyncPhase.WAITING)
    }

    private fun enabled(): Boolean = prefs.getBoolean(BiBiLinkPreferences.CLIPBOARD_KEY, false)

    private fun refresh() {
        if (!enabled()) {
            closeSession()
            updateStatus(BiBiClipboardSyncPhase.WAITING)
            return
        }
        if (!visible) {
            if (session == null) updateStatus(BiBiClipboardSyncPhase.WAITING)
            return
        }
        session?.let {
            it.refresh.trySend(Unit)
            return
        }
        val host = BiBiHost.entries.firstOrNull { app.packageManager.resolveService(serviceIntent(it), 0) != null }
        if (host == null) {
            updateStatus(BiBiClipboardSyncPhase.ERROR)
            return
        }
        val active = Session(host)
        session = active
        updateStatus(BiBiClipboardSyncPhase.CONNECTING)
        active.job = scope.launch { runSession(active) }
    }

    private fun closeSession() {
        val active = session ?: return
        session = null
        stopObserving()
        active.job?.cancel()
    }

    private suspend fun runSession(active: Session) {
        var bound = false
        var binder: IBinder? = null
        try {
            bound = app.bindService(serviceIntent(active.host), active, Context.BIND_AUTO_CREATE)
            if (!bound) return
            binder = withTimeoutOrNull(3_000L) { active.connected.await() } ?: return
            active.acceptsRequests = true
            do {
                val result = withContext(Dispatchers.IO) {
                    transact(binder, TRANSACTION_ACTIVATE, active.id)
                }
                if (result != RESULT_OK) {
                    Log.w(TAG, "BiBi clipboard activation rejected: result=$result")
                    return
                }
                updateStatus(BiBiClipboardSyncPhase.CONNECTED)
            } while (active.refresh.receiveCatching().isSuccess)
        } catch (error: RemoteException) {
            Log.w(TAG, "BiBi clipboard service disconnected", error)
        } catch (error: SecurityException) {
            Log.w(TAG, "BiBi clipboard binding rejected", error)
        } finally {
            if (session === active) {
                session = null
                stopObserving()
                updateStatus(BiBiClipboardSyncPhase.ERROR)
            }
            try {
                if (binder?.isBinderAlive == true) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        transact(binder, TRANSACTION_DEACTIVATE, active.id)
                    }
                }
            } catch (error: RemoteException) {
                Log.w(TAG, "BiBi clipboard service disconnected during deactivation", error)
            } finally {
                if (bound) app.unbindService(active)
            }
        }
    }

    private fun serviceIntent(host: BiBiHost) = Intent(ACTION_BIND).setComponent(ComponentName(host.packageName, SERVICE))

    private fun transact(binder: IBinder, code: Int, id: String): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE)
            if (code == TRANSACTION_ACTIVATE) data.writeInt(ACTIVATION_VERSION)
            data.writeString(id)
            if (code == TRANSACTION_ACTIVATE) data.writeString(app.packageName)
            if (!binder.transact(code, data, reply, 0)) return RESULT_UNAVAILABLE
            reply.readException()
            return reply.readInt()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun updateStatus(status: BiBiClipboardSyncPhase) {
        connectionState.value = status
    }

    private fun readClipboard(): Pair<String?, Boolean>? {
        val clip = clipboard.primaryClip ?: return null
        val sensitive = clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
        return (if (sensitive) null else clip.getItemAt(0).text?.toString()?.takeIf(String::isNotEmpty)) to sensitive
    }

    private fun stopObserving() {
        if (subscription != null) clipboard.removePrimaryClipChangedListener(clipboardListener)
        subscription = null
        lastRemoteWrite = null
    }

    private inner class Session(val host: BiBiHost) : ServiceConnection {
        val id = UUID.randomUUID().toString()
        val connected = CompletableDeferred<IBinder?>()
        val refresh = Channel<Unit>(Channel.CONFLATED)
        var acceptsRequests = false
        var job: Job? = null

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            connected.complete(service)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            acceptsRequests = false
            connected.complete(null)
            refresh.close()
        }

        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
    }

    private inner class HostReceiver(val host: BiBiHost) : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(EXTRA_PROTOCOL, 0) != BROADCAST_VERSION) {
                resultCode = RESULT_PROTOCOL_MISMATCH
                return
            }
            val active = session
            if (!enabled() || active?.host != host || !active.acceptsRequests) {
                resultCode = RESULT_UNAVAILABLE
                return
            }
            val extras = getResultExtras(true)!!
            extras.putString(EXTRA_TARGET, app.packageName)
            extras.putBoolean("supports_clipboard", true)
            resultCode = when (intent.action) {
                ACTION_GET -> {
                    val snapshot = readClipboard()
                    val text = snapshot?.first
                    extras.putBoolean("is_clipboard_sensitive", snapshot?.second == true)
                    if (text == null) {
                        RESULT_CLIPBOARD_FAILED
                    } else {
                        extras.putString(EXTRA_TEXT, text)
                        extras.putInt("clipboard_text_chars", text.length)
                        RESULT_OK
                    }
                }
                ACTION_SET -> {
                    val text = intent.getCharSequenceExtra(EXTRA_TEXT)?.toString()
                    if (text.isNullOrEmpty()) {
                        RESULT_BAD_REQUEST
                    } else {
                        lastRemoteWrite = text to SystemClock.elapsedRealtime()
                        clipboard.setPrimaryClip(ClipData.newPlainText("SyncClipboard", text))
                        RESULT_OK
                    }
                }
                ACTION_START_OBSERVING -> {
                    val token = intent.getStringExtra(EXTRA_TOKEN)
                    if (token.isNullOrEmpty()) {
                        RESULT_BAD_REQUEST
                    } else {
                        if (subscription == null) clipboard.addPrimaryClipChangedListener(clipboardListener)
                        subscription = token
                        RESULT_OK
                    }
                }
                ACTION_STOP_OBSERVING -> {
                    stopObserving()
                    RESULT_OK
                }
                else -> RESULT_BAD_REQUEST
            }
        }
    }

    companion object {
        private val connectionState = MutableStateFlow(BiBiClipboardSyncPhase.WAITING)
        val status = connectionState.asStateFlow()

        private const val TAG = "BiBiClipboard"
        private const val SERVICE = "com.brycewg.asrkb.imebridge.ImeBridgeClipboardSyncService"
        private const val ACTION_PREFIX = "com.brycewg.asrkb.imebridge.action."
        private const val ACTION_BIND = ACTION_PREFIX + "BIND_CLIPBOARD_SYNC_RUNTIME"
        private const val ACTION_GET = ACTION_PREFIX + "GET_CLIPBOARD_TEXT"
        private const val ACTION_SET = ACTION_PREFIX + "SET_CLIPBOARD_TEXT"
        private const val ACTION_START_OBSERVING = ACTION_PREFIX + "START_CLIPBOARD_OBSERVE"
        private const val ACTION_STOP_OBSERVING = ACTION_PREFIX + "STOP_CLIPBOARD_OBSERVE"
        private const val ACTION_CHANGED = ACTION_PREFIX + "CLIPBOARD_TEXT_CHANGED"
        private const val EXTRA_PROTOCOL = "protocol_version"
        private const val EXTRA_TARGET = "target_package"
        private const val EXTRA_TOKEN = "clipboard_subscription_token"
        private const val EXTRA_TEXT = "text"
        private const val ACTIVATION_VERSION = 2
        private const val BROADCAST_VERSION = 1
        private const val TRANSACTION_ACTIVATE = IBinder.FIRST_CALL_TRANSACTION
        private const val TRANSACTION_DEACTIVATE = IBinder.FIRST_CALL_TRANSACTION + 1
        private const val RESULT_OK = 1
        private const val RESULT_UNAVAILABLE = 0
        private const val RESULT_PROTOCOL_MISMATCH = -2
        private const val RESULT_BAD_REQUEST = -7
        private const val RESULT_CLIPBOARD_FAILED = -10
    }
}
