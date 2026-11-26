/* Streams CyIME's captured PCM to the BiBi Keyboard external speech service. */
package com.kingzcheung.xime.bibi

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import com.kingzcheung.xime.R
import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.speech.AsrBackend
import com.kingzcheung.xime.speech.RecognitionState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class BiBiSpeechBackend(
    private val context: Context,
    private val editor: BiBiEditorLink.Target?
) : AsrBackend {
    override val name: String get() = context.getString(R.string.bibi_name)
    override val finishTimeoutMs = FINISH_TIMEOUT_MS + 5_000L
    override val resultKeepsPunctuation = true

    private val main = Handler(Looper.getMainLooper())
    private val finished = CountDownLatch(1)
    private var resultCallback: (String) -> Unit = {}
    private var partialCallback: ((String) -> Unit)? = null
    private var errorCallback: (String) -> Unit = {}

    private var connection: ServiceConnection? = null

    @Volatile private var remote: IBinder? = null

    @Volatile private var sessionId = 0

    @Volatile private var finalText: String? = null

    @Volatile private var failed = false

    @Volatile private var abandoned = false
    private var initial: BiBiEditorLink.Snapshot? = null
    private var observingCorrections = false

    override fun setCallbacks(
        onResult: (String) -> Unit,
        onPartialResult: ((String) -> Unit)?,
        onStateChange: (RecognitionState) -> Unit,
        onError: (String) -> Unit
    ) {
        resultCallback = onResult
        partialCallback = onPartialResult
        errorCallback = onError
    }

    override fun initialize(): Boolean = true

    override fun isAvailable(): Boolean = BiBiHost.entries.any {
        context.packageManager.resolveService(serviceIntent(it), 0) != null
    }

    override fun start(): Boolean {
        val host = BiBiHost.entries.firstOrNull { context.packageManager.resolveService(serviceIntent(it), 0) != null }
            ?: startError(R.string.bibi_not_installed)
        val connected = CountDownLatch(1)
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                remote = service
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (sessionId > 0 && finalText == null && !abandoned) fail(R.string.bibi_connection_failed)
                finished.countDown()
                connected.countDown()
            }

            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
        }
        if (!context.bindService(serviceIntent(host), binding, Context.BIND_AUTO_CREATE)) {
            startError(R.string.bibi_connection_failed)
        }
        connection = binding
        if (!connected.await(3, TimeUnit.SECONDS)) startError(R.string.bibi_connection_failed)
        val binder = remote ?: startError(R.string.bibi_connection_failed)

        val id = binder.callInt(START_PCM) {
            writeInt(0) // BiBi uses its configured ASR and processing settings.
            writeStrongBinder(callback)
        }
        if (id == null || id <= 0) {
            startError(
                when (id) {
                    -2 -> R.string.bibi_busy
                    -3 -> R.string.bibi_voice_disabled
                    -5 -> R.string.bibi_vendor_unsupported
                    else -> R.string.bibi_connection_failed
                }
            )
        }
        sessionId = id
        attachEditorContext(binder, id)
        return true
    }

    override fun start(language: InputLanguage): Boolean = start()

    // BiBi owns language selection for the entire utterance.
    override fun canContinueIn(language: InputLanguage): Boolean = true

    private fun attachEditorContext(binder: IBinder, id: Int) {
        val target = editor ?: return
        // The OSS service omits these optional transactions.
        val requirements = binder.callInt(GET_INPUT_REQUIREMENTS) { writeInt(id) } ?: return
        if (requirements == 0) return
        val snapshot = target.read() ?: return
        if (!target.isCurrent()) return
        val attached = binder.callInt(SET_INPUT_CONTEXT) {
            writeInt(id)
            writeLong(target.generation)
            writeInt(target.inputType)
            writeInt(target.imeOptions)
            writeString(snapshot.before)
            writeString(snapshot.after)
        }
        if (attached == 1 && requirements and CORRECTION_REPORT != 0) initial = snapshot
    }

    override fun processAudioChunk(buffer: ByteArray) {
        if (failed || finalText != null) return
        remote?.call(WRITE_PCM) {
            writeInt(sessionId)
            writeByteArray(buffer)
            writeInt(16_000)
            writeInt(1)
        }
    }

    override fun stop() {
        try {
            val binder = remote ?: return
            if (failed || abandoned) return
            if (finalText == null) {
                binder.call(FINISH_PCM) { writeInt(sessionId) }
                if (!finished.await(FINISH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    fail(R.string.bibi_timeout)
                    return
                }
            }
            if (abandoned || failed) return
            resultCallback(finalText.orEmpty())
        } finally {
            if (finalText == null) {
                cancel()
            } else {
                main.post { if (!observingCorrections) unbind() }
            }
        }
    }

    fun onCommitted(text: String) {
        val target = editor ?: return
        val snapshot = initial ?: return
        val binder = remote ?: return
        val id = sessionId
        observingCorrections = target.observe(
            expected = BiBiEditorLink.Snapshot(
                (snapshot.before + text).takeLast(BiBiEditorLink.MAX_CONTEXT_CHARS),
                snapshot.after
            ),
            report = { edited, reason ->
                binder.callInt(REPORT_EDIT) {
                    writeInt(id)
                    writeLong(target.generation)
                    writeString(edited.before)
                    writeString(edited.after)
                    writeString(reason)
                }
            },
            close = ::unbind
        )
    }

    override fun abandonFinishing() {
        abandoned = true
        finished.countDown()
    }

    override fun cancel() {
        abandoned = true
        try {
            if (sessionId > 0 && finalText == null && remote?.isBinderAlive == true) {
                remote?.call(CANCEL) { writeInt(sessionId) }
            }
        } finally {
            unbind()
        }
    }

    override fun release() = cancel()

    @Synchronized
    private fun unbind() {
        connection?.let(context::unbindService)
        connection = null
    }

    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code !in ON_STATE..ON_AMPLITUDE) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(CALLBACK)
            val id = data.readInt()
            if (!abandoned && (sessionId == 0 || id == sessionId)) {
                when (code) {
                    ON_PARTIAL -> partialCallback?.invoke(data.readString().orEmpty())
                    ON_FINAL -> {
                        finalText = data.readString().orEmpty()
                        finished.countDown()
                    }
                    ON_ERROR -> if (id > 0) {
                        val errorCode = data.readInt()
                        Log.w(TAG, "BiBi recognition error: code=$errorCode")
                        fail(R.string.bibi_recognition_failed)
                        finished.countDown()
                    }
                }
            }
            reply?.writeNoException()
            return true
        }
    }

    private fun startError(message: Int): Nothing = error(context.getString(message))

    private fun fail(message: Int) {
        failed = true
        errorCallback(context.getString(message))
    }

    private fun serviceIntent(host: BiBiHost) = Intent().setComponent(ComponentName(host.packageName, SERVICE))

    private inline fun IBinder.call(code: Int, write: Parcel.() -> Unit) {
        transaction(code, write) { Unit }
    }

    private inline fun IBinder.callInt(code: Int, write: Parcel.() -> Unit): Int? = transaction(code, write) { readInt() }

    private inline fun <T> IBinder.transaction(code: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            if (!transact(code, data, reply, 0)) return null
            reply.readException()
            return reply.read()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private companion object {
        const val TAG = "BiBiSpeech"
        const val SERVICE = "com.brycewg.asrkb.api.ExternalSpeechService"
        const val DESCRIPTOR = "com.brycewg.asrkb.aidl.IExternalSpeechService"
        const val CALLBACK = "com.brycewg.asrkb.aidl.ISpeechCallback"
        const val CANCEL = IBinder.FIRST_CALL_TRANSACTION + 2
        const val START_PCM = IBinder.FIRST_CALL_TRANSACTION + 6
        const val WRITE_PCM = IBinder.FIRST_CALL_TRANSACTION + 7
        const val FINISH_PCM = IBinder.FIRST_CALL_TRANSACTION + 8
        const val GET_INPUT_REQUIREMENTS = IBinder.FIRST_CALL_TRANSACTION + 9
        const val SET_INPUT_CONTEXT = IBinder.FIRST_CALL_TRANSACTION + 10
        const val REPORT_EDIT = IBinder.FIRST_CALL_TRANSACTION + 11
        const val ON_STATE = IBinder.FIRST_CALL_TRANSACTION
        const val ON_PARTIAL = IBinder.FIRST_CALL_TRANSACTION + 1
        const val ON_FINAL = IBinder.FIRST_CALL_TRANSACTION + 2
        const val ON_ERROR = IBinder.FIRST_CALL_TRANSACTION + 3
        const val ON_AMPLITUDE = IBinder.FIRST_CALL_TRANSACTION + 4
        const val CORRECTION_REPORT = 1 shl 1
        const val FINISH_TIMEOUT_MS = 30_000L
    }
}
