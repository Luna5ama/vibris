package dev.luna5ama.vibris.replay

import dev.luna5ama.vibris.common.CaptureData
import dev.luna5ama.vibris.common.parseReplayCliOptions
import dev.luna5ama.glwrapper.base.glFinish
import dev.luna5ama.kmogus.Arr
import dev.luna5ama.kmogus.MemoryStack
import org.lwjgl.glfw.Callbacks.glfwFreeCallbacks
import org.lwjgl.glfw.GLFW.*
import org.lwjgl.glfw.GLFWErrorCallback
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GLCapabilities
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.Path
import kotlin.time.DurationUnit
import kotlin.time.measureTime

lateinit var glCapabilities: GLCapabilities

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--bench") {
        require(args.size == 3) { "Usage: --bench <case.json> <output-directory>" }
        runComputeBench(Path(args[1]), Path(args[2]))
        return
    }
    val options = parseReplayCliOptions(args)
    val capturePath = options.capturePath
    check(capturePath.exists()) { "Capture file does not exist: $capturePath" }
    println("Loading OpenGL replay capture from $capturePath")

    val replayFrames = options.frameLimit

    withHiddenGlContext { window ->
        var focused = true
        glfwSetWindowFocusCallback(window) { _, focus ->
            focused = focus
        }

        glfwSwapInterval(1)

        println("Loading capture resources")
        val captureData: CaptureData
        measureTime {
            captureData = CaptureData.load(capturePath)
        }.also {
            println("%.2f ms".format(it.toDouble(DurationUnit.MILLISECONDS)))
        }
        println("Creating OpenGL replay instance")
        val replayInstance = GLReplayInstance(captureData, capturePath, options.shaderPath, options.shaderPasses)
        println("OpenGL replay instance ready")

        try {
            if (replayFrames != null) {
                repeat(replayFrames.toInt()) { frame ->
                    println("Executing OpenGL replay frame $frame")
                    MemoryStack {
                        replayInstance.execute()
                    }
                    glfwSwapBuffers(window)
                    glFinish()
                    println("Finished OpenGL replay frame $frame")
                }
            } else {
                while (!glfwWindowShouldClose(window)) {
                    glfwPollEvents()
                    if (focused) {
                        Thread.sleep(5)
                    } else {
                        Thread.sleep(25)
                    }
                    MemoryStack {
                        replayInstance.execute()
                    }
                    glfwSwapBuffers(window)
                    glFinish()
                }
            }
        } finally {
            println("Destroying OpenGL replay instance")
            replayInstance.destroy()
        }

        println("OpenGL replay finished")
    }
}

internal fun <T> withHiddenGlContext(block: (Long) -> T): T {
    val callback = GLFWErrorCallback.createPrint(System.err)
    val previous = glfwSetErrorCallback(callback)
    try {
        check(glfwInit()) { "Failed to initialize GLFW" }
        try {
            glfwDefaultWindowHints()
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4)
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6)
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE)
            glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE)
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE)
            val window = glfwCreateWindow(800, 600, "vibris OpenGL", 0L, 0L)
            check(window != 0L) { "Failed to create an OpenGL 4.6 context" }
            try {
                glfwMakeContextCurrent(window)
                if (GL.getFunctionProvider() == null) GL.create()
                glCapabilities = GL.createCapabilities()
                try {
                    return MemoryStack { block(window) }
                } finally {
                    GL.setCapabilities(null)
                    GL.destroy()
                }
            } finally {
                glfwFreeCallbacks(window)
                glfwDestroyWindow(window)
            }
        } finally {
            glfwTerminate()
        }
    } finally {
        glfwSetErrorCallback(previous)
        callback.free()
    }
}

inline fun <R> Path.useMapped(crossinline block: (Arr) -> R): R {
    return try {
        FileChannel.open(this).use { fileChannel ->
            Arena.ofConfined().use { arena ->
                val segment = fileChannel.map(FileChannel.MapMode.READ_ONLY, 0, fileChannel.size(), arena)
                block(Arr.wrap(segment.address(), segment.byteSize()))
            }
        }
    } catch (_: UnsupportedOperationException) {
        Files.newInputStream(this).use {
            Arena.ofConfined().use { arena ->
                val bytes = it.readAllBytes()
                val segment = arena.allocate(bytes.size.toLong(), 16)
                MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, 0, bytes.size)
                block(Arr.wrap(segment.address(), segment.byteSize()))
            }
        }
    }
}
