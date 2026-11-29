package com.wangzan101.mika.wemika

import android.os.SystemClock
import android.util.Log

internal enum class MonitorSource { Notification, Poll }
internal enum class MonitorOutcome { Draft, Duplicate, Unenrolled, UnsupportedNotice, Failed, ListenerUnavailable, NoNotice }

/** Bounded diagnostics, with no notification keys, timestamps, contacts, or message text. */
internal object WemikaMonitorDiagnostics {
    private val lastLogged = mutableMapOf<Pair<MonitorSource, MonitorOutcome>, Long>()

    @Synchronized
    fun report(source: MonitorSource, outcome: MonitorOutcome): Boolean {
        val key = source to outcome
        val now = SystemClock.elapsedRealtime()
        if (lastLogged[key]?.let { now - it < 30_000L } != true) {
            Log.i("WeMikaMonitor", "source=${source.name.lowercase()} outcome=${outcome.name.lowercase()}")
            lastLogged[key] = now
        }
        return outcome == MonitorOutcome.Draft
    }
}
