package com.nuvio.tv.ui.screens.player

import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import java.util.concurrent.ConcurrentHashMap

/**
 * The latest values mpv has reported for the properties it was asked to observe.
 *
 * Reading a property from mpv waits until its core thread is free, so one stuck decoder froze the
 * whole app when the main thread asked. mpv pushes these values instead, and reading them here
 * never waits. Safe to use from any thread.
 */
internal class MpvPropertyCache : MPV.EventObserver {
    private val values = ConcurrentHashMap<String, Any>()

    fun boolean(name: String): Boolean? = values[name] as? Boolean
    fun double(name: String): Double? = values[name] as? Double
    fun string(name: String): String? = values[name] as? String

    /** Shows a value just set by the app before mpv confirms it. */
    fun put(name: String, value: Any) {
        values[name] = value
    }

    override fun event(eventId: Int, data: MPVNode) = Unit

    /** mpv reports a property that has no value (any more) without one. */
    override fun eventProperty(property: String) {
        values.remove(property)
    }

    override fun eventProperty(property: String, value: Long) = put(property, value)
    override fun eventProperty(property: String, value: Boolean) = put(property, value)
    override fun eventProperty(property: String, value: String) = put(property, value)
    override fun eventProperty(property: String, value: Double) = put(property, value)
    override fun eventProperty(property: String, value: MPVNode) = Unit
}
