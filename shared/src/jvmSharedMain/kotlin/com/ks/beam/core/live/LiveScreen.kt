package com.ks.beam.core.live

data class LiveWindow(val id: Long, val app: String, val title: String)
data class LiveArea(val x: Double, val y: Double, val width: Double, val height: Double)
sealed interface LiveWhat { data class Window(val id: Long) : LiveWhat; data class Part(val display: Long, val area: LiveArea) : LiveWhat; data class Whole(val display: Long) : LiveWhat; data class SecondScreen(val width: Int, val height: Int) : LiveWhat }
data class LiveFormat(val width: Int, val height: Int, val sps: ByteArray, val pps: ByteArray)
interface LiveSink { fun format(f: LiveFormat); fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean); fun ended(reason: LiveEnd) }
enum class LiveEnd { Stopped, WindowClosed, NoPermission, Failed }
interface LiveCapture : AutoCloseable {
    fun requestKeyframe()
    fun move(area: LiveArea)
    /** The most the encoder sends, in bits per second; 0 when its rate cannot be changed. */
    val topBitRate: Int get() = 0
    /** Changes the running encoder; one that refuses keeps its rate. Any thread. */
    fun setBitRate(bitsPerSecond: Int) {}
}
interface ScreenSource { fun permitted(): Boolean; fun askPermission(); fun canAddScreen(): Boolean; fun windows(): List<LiveWindow>; fun displays(): List<Long>; fun start(what: LiveWhat, sink: LiveSink): LiveCapture }
