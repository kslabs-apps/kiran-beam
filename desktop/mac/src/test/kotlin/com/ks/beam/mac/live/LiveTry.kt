package com.ks.beam.mac.live

import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveCapture
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.desktop.live.NativeScreenSource
import java.awt.EventQueue
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.SwingConstants
import javax.swing.Timer
import kotlin.system.exitProcess

/** The DEV command `desktop/mac/aiDevTest/live-try.sh`: real captures, for a person who watches. */
fun main(args: Array<String>) {
    val folder = File(args[0]).apply { mkdirs() }
    val mode = args.getOrNull(1) ?: "help"
    val source = NativeScreenSource()
    if (mode == "ask") { source.askPermission(); println("Answer macOS's question, then start again."); exitProcess(0) }
    if (!source.permitted()) {
        println("Screen Recording is not allowed for the app this runs in. 'live-try.sh ask' opens macOS's question.")
        exitProcess(1)
    }
    val screen = source.displays().firstOrNull() ?: error("no display")
    when (mode) {
        "windows" -> source.windows().forEach { println("${it.id}  ${it.app}  ${it.title}") }
        "window" -> run(source, folder, LiveWhat.Window(args.getOrNull(2)?.toLong() ?: error("which window? see 'windows'")), 10)
        "whole" -> run(source, folder, LiveWhat.Whole(screen), 10)
        "part" -> run(source, folder, LiveWhat.Part(screen, LiveArea(0.0, 0.0, 640.0, 360.0)), 10) { capture, i ->
            capture.move(LiveArea(i * 5.0, i * 3.0, 640.0, 360.0))
        }
        "second" -> {
            println("A second screen named \"Kiran Beam: TV\" comes for 30 seconds. Move a window onto it.")
            run(source, folder, LiveWhat.SecondScreen(1920, 1080), 30)
        }
        "own" -> own(source, folder)
        else -> println("own | windows | window <number> | part | whole | second | ask")
    }
    exitProcess(0)
}

private fun own(source: NativeScreenSource, folder: File) {
    lateinit var frame: JFrame
    var closing = false
    EventQueue.invokeAndWait {
        val label = JLabel("0", SwingConstants.CENTER).apply { font = Font("Menlo", Font.PLAIN, 40) }
        frame = JFrame("Kiran Beam test").apply {
            add(label)
            setSize(480, 300)
            focusableWindowState = false
            setLocation(GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds.let { it.x + it.width - 500 }, 100)
            isVisible = true
            toBack()
        }
        var n = 0
        Timer(50) { if (!closing) label.text = "${++n}" }.start()
    }
    Thread.sleep(700)
    val id = TestNative.lib.ks_test_own_window()
    check(id != 0L) { "the test window did not open" }
    // Bigger after 2 seconds, still from 4 seconds, closed after 6: it must end with WindowClosed.
    run(source, folder, LiveWhat.Window(id), 8) { _, i ->
        when (i) {
            20 -> EventQueue.invokeLater { frame.setSize(640, 400) }
            40 -> closing = true
            60 -> EventQueue.invokeLater { frame.dispose() }
        }
    }
}

/** Captures for [seconds]; [every] runs ten times a second. Then the numbers, and the first and last picture. */
private fun run(source: NativeScreenSource, folder: File, what: LiveWhat, seconds: Int, every: (LiveCapture, Int) -> Unit = { _, _ -> }) {
    val r = Recorder()
    val began = System.nanoTime()
    val capture = source.start(what, r)
    Runtime.getRuntime().addShutdownHook(Thread { capture.close() })
    for (i in 0 until seconds * 10) {
        if (r.ends.isNotEmpty()) break
        every(capture, i)
        if (i == seconds * 5) capture.requestKeyframe()
        Thread.sleep(100)
    }
    val length = (System.nanoTime() - began) / 1e9
    capture.close()
    r.awaitEnd()
    println("ended: ${r.ends}; sizes: ${r.formats.map { "${it.width}x${it.height}" }}")
    if (r.frames.isEmpty()) return println("no picture came")
    val late = r.frames.map { TimeUnit.NANOSECONDS.toMicros(it.atNs) - it.ptsUs }.sorted()
    println("first picture after ${(r.frames[0].atNs - began) / 1_000_000} ms; ${r.frames.size} pictures (${r.frames.count { it.key }} keyframes) in ${"%.1f".format(length)} s; " +
        "${"%.1f".format(r.frames.sumOf { it.bytes.size } * 8 / length / 1e6)} Mbit/s; on the screen to encoded: ${late[late.size / 2] / 1000} ms middle, ${late[late.size * 95 / 100] / 1000} ms for 95 of 100")
    println("pictures per second: " + (0..length.toInt()).map { s -> r.frames.count { (it.atNs - began) / 1_000_000_000 == s.toLong() } })
    var bad = 0
    r.frames.forEachIndexed { i, f ->
        if (TestNative.lib.ks_test_decode(f.bytes, f.bytes.size) != 0) bad++
        if (i == 0) TestNative.lib.ks_test_save(File(folder, "first.png").path)
    }
    TestNative.lib.ks_test_save(File(folder, "last.png").path)
    println("could not be decoded: $bad; pictures in $folder")
}
