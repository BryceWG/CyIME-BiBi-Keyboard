/* The clipboard connection state shown in CyIME settings. */
package com.kingzcheung.xime.bibi

internal enum class BiBiClipboardSyncPhase {
    WAITING,
    CONNECTING,
    CONNECTED,
    ERROR
}
