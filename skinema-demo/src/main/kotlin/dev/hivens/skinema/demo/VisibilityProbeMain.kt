package dev.hivens.skinema.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.awt.event.WindowStateListener
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay

/**
 * Which "is this window visible" signals reach a Compose Desktop window.
 * Asks for a frame on every refresh (like the old surface), and once a second
 * prints how many it got, the lifecycle state, and what AWT says about the
 * window. AWT window events print as they arrive.
 * usage: VisibilityProbeMainKt <title>
 */
fun main(args: Array<String>) {
    val title = args.getOrElse(0) { "skinema visibility probe" }
    // Wall time, so the log lines up with what the scenario script did when.
    fun stamp() = "%.2f".format(System.currentTimeMillis() / 1000.0)
    application {
        Window(onCloseRequest = ::exitApplication, title = title) {
            val awtWindow = window
            val frames = remember { AtomicLong(0) }
            var tick by remember { mutableLongStateOf(0L) }
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            LaunchedEffect(Unit) {
                awtWindow.addWindowListener(object : WindowAdapter() {
                    override fun windowIconified(e: WindowEvent) = println("${stamp()} EVENT iconified")
                    override fun windowDeiconified(e: WindowEvent) = println("${stamp()} EVENT deiconified")
                    override fun windowActivated(e: WindowEvent) = println("${stamp()} EVENT activated")
                    override fun windowDeactivated(e: WindowEvent) = println("${stamp()} EVENT deactivated")
                })
                awtWindow.addWindowStateListener(WindowStateListener { e ->
                    println("${stamp()} EVENT state ${e.oldState} -> ${e.newState}")
                })
                awtWindow.addWindowFocusListener(object : WindowFocusListener {
                    override fun windowGainedFocus(e: WindowEvent) = println("${stamp()} EVENT focus gained")
                    override fun windowLostFocus(e: WindowEvent) = println("${stamp()} EVENT focus lost")
                })
                awtWindow.addComponentListener(object : ComponentAdapter() {
                    override fun componentShown(e: ComponentEvent) = println("${stamp()} EVENT shown")
                    override fun componentHidden(e: ComponentEvent) = println("${stamp()} EVENT hidden")
                })
            }
            LaunchedEffect(Unit) {
                while (true) {
                    withFrameNanos { }
                    frames.incrementAndGet()
                }
            }
            LaunchedEffect(Unit) {
                var last = 0L
                while (true) {
                    delay(1_000)
                    val now = frames.get()
                    println(
                        "${stamp()} TICK frames/s=${now - last} lifecycle=${lifecycle.currentState} " +
                            "showing=${awtWindow.isShowing} visible=${awtWindow.isVisible} " +
                            "focused=${awtWindow.isFocused} active=${awtWindow.isActive} extendedState=${awtWindow.extendedState}",
                    )
                    last = now
                    tick++
                }
            }
            Text("probe $tick", color = Color.White, modifier = Modifier.fillMaxSize().background(Color.DarkGray))
        }
    }
}
