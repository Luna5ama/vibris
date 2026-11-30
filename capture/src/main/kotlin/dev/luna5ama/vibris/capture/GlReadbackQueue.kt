package dev.luna5ama.vibris.capture

import dev.vibris.api.CancellationToken
import org.lwjgl.opengl.GL11C
import org.lwjgl.opengl.GL15C
import org.lwjgl.opengl.GL30C
import org.lwjgl.opengl.GL32C
import org.lwjgl.opengl.GL44C
import org.lwjgl.opengl.GL45C
import org.lwjgl.system.MemoryUtil
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.function.Function
import java.util.function.IntConsumer

/** GL submissions, polling and destruction belong to the thread owning the current context. */
class GlReadbackQueue @JvmOverloads constructor(
    private val byteLimit: Long = 1024L * 1024 * 1024,
    private val slotLimit: Int = 24,
) : AutoCloseable {
    init {
        require(byteLimit > 0 && slotLimit > 0)
    }

    private class Slot(val buffer: Int, val size: Int, val mapping: ByteBuffer)
    private class Transfer(
        val slot: Slot,
        val fence: Long,
        val cancellation: CancellationToken,
        val complete: (Throwable?) -> Unit,
    ) {
        var abandoned = false
    }

    private val free = ArrayList<Slot>()
    private val pending = ArrayDeque<Transfer>()
    private val completed = ConcurrentLinkedQueue<Slot>()
    private val slots = HashSet<Slot>()
    private val copyLock = Any()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vibris-readback-output").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private var allocated = 0L
    private var inFlight = 0L
    private var idleSince = 0L
    private var needsFlush = false
    var peakInFlightBytes = 0L
        private set
    @Volatile private var closed = false

    fun <T> submit(
        size: Int,
        cancellation: CancellationToken,
        enqueue: IntConsumer,
        consume: Function<ByteBuffer, T>,
    ): CompletionStage<T> {
        check(!closed) { "GPU readback is closed" }
        cancellation.throwIfCancellationRequested()
        require(size >= 0)
        reclaim()
        val slot = acquire(size.coerceAtLeast(1))
        val result = CompletableFuture<T>()
        try {
            if (size > 0) enqueue.accept(slot.buffer)
            val fence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            check(fence != 0L) { "Could not create GPU readback fence" }
            needsFlush = true
            pending.addLast(Transfer(slot, fence, cancellation) { error ->
                if (error != null) {
                    result.completeExceptionally(error)
                } else {
                    worker.execute {
                        var value: T? = null
                        var failure: Throwable? = null
                        var cpu: ByteBuffer? = null
                        try {
                            cancellation.throwIfCancellationRequested()
                            synchronized(copyLock) {
                                if (closed) throw CancellationException("GPU readback is closed")
                                cpu = MemoryUtil.memAlloc(size).order(ByteOrder.nativeOrder())
                                MemoryUtil.memCopy(MemoryUtil.memAddress(slot.mapping), MemoryUtil.memAddress(cpu!!), size.toLong())
                            }
                            cancellation.throwIfCancellationRequested()
                            value = consume.apply(requireNotNull(cpu))
                        } catch (exception: Throwable) {
                            failure = exception
                        } finally {
                            try {
                                // Minecraft may load LWJGL 3.3, which only has the Buffer overload.
                                cpu?.let { MemoryUtil.memFree(it as Buffer) }
                            } catch (cleanup: Throwable) {
                                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
                            } finally {
                                completed.add(slot)
                            }
                        }
                        if (failure == null) result.complete(value) else result.completeExceptionally(failure)
                    }
                }
            })
            return result.minimalCompletionStage()
        } catch (failure: Throwable) {
            // A failed submission may already have issued commands that reference this store.
            discard(slot)
            throw failure
        }
    }

    fun poll() {
        if (closed) return
        reclaim()
        if (needsFlush) {
            GL11C.glFlush()
            needsFlush = false
        }
        val cancelled = pending.filter { !it.abandoned && it.cancellation.isCancellationRequested() }
        for (transfer in cancelled) {
            // Nothing has read the mapping yet. The action can settle but the GPU still owns the slot.
            transfer.abandoned = true
            transfer.complete(CancellationException("GPU readback was cancelled"))
        }
        while (true) {
            val transfer = pending.firstOrNull()
            if (transfer == null) {
                if (inFlight == 0L && free.isNotEmpty()) {
                    val now = System.nanoTime()
                    if (idleSince == 0L) idleSince = now
                    if (now - idleSince >= 3_000_000_000L) {
                        free.forEach(::drop)
                        free.clear()
                    }
                }
                return
            }
            val status = GL32C.glClientWaitSync(transfer.fence, 0, 0L)
            if (status == GL32C.GL_TIMEOUT_EXPIRED) return
            pending.removeFirst()
            GL32C.glDeleteSync(transfer.fence)
            if (status == GL32C.GL_ALREADY_SIGNALED || status == GL32C.GL_CONDITION_SATISFIED) {
                if (transfer.abandoned) recycle(transfer.slot) else transfer.complete(null)
            } else {
                discard(transfer.slot)
                if (!transfer.abandoned) {
                    transfer.complete(IllegalStateException("GPU readback fence failed: " + status))
                }
            }
        }
    }

    private fun reclaim() {
        while (true) {
            val slot = completed.poll() ?: return
            recycle(slot)
        }
    }

    private fun recycle(slot: Slot) {
        inFlight -= slot.size
        free.add(slot)
    }

    private fun acquire(size: Int): Slot {
        val existing = free.filter { it.size >= size }.minByOrNull { it.size }
        if (existing != null) {
            free.remove(existing)
            return retain(existing)
        }
        while (free.isNotEmpty() && (slots.size >= slotLimit || allocated + size > byteLimit)) {
            val idle = free.removeLast()
            drop(idle)
        }
        check(slots.size < slotLimit && allocated + size <= byteLimit) {
            "GPU readback capacity exceeded (${slots.size - free.size} occupied slots, $inFlight bytes in flight; " +
                "$size bytes requested). Retry with fewer concurrent captures."
        }
        val buffer = GL45C.glCreateBuffers()
        check(buffer != 0) { "Could not create GPU readback buffer" }
        try {
            val flags = GL30C.GL_MAP_READ_BIT or GL44C.GL_MAP_PERSISTENT_BIT or GL44C.GL_MAP_COHERENT_BIT
            GL45C.glNamedBufferStorage(buffer, size.toLong(), flags or GL44C.GL_CLIENT_STORAGE_BIT)
            val mapped = checkNotNull(GL45C.glMapNamedBufferRange(buffer, 0, size.toLong(), flags)) {
                "Could not map GPU readback buffer"
            }
            val slot = Slot(buffer, size, mapped)
            slots.add(slot)
            allocated += size
            return retain(slot)
        } catch (failure: Throwable) {
            GL15C.glDeleteBuffers(buffer)
            throw failure
        }
    }

    private fun retain(slot: Slot): Slot {
        idleSince = 0
        inFlight += slot.size
        peakInFlightBytes = maxOf(peakInFlightBytes, inFlight)
        return slot
    }

    private fun discard(slot: Slot) {
        inFlight -= slot.size
        drop(slot)
    }

    private fun drop(slot: Slot) {
        slots.remove(slot)
        allocated -= slot.size
        GL15C.glDeleteBuffers(slot.buffer)
    }

    /** The GL context is going away. A CPU copy already in progress must release its mapping first. */
    override fun close() {
        if (closed) return
        closed = true
        synchronized(copyLock) {
            slots.forEach { GL15C.glDeleteBuffers(it.buffer) }
        }
        slots.clear()
        free.clear()
        for (transfer in pending) {
            GL32C.glDeleteSync(transfer.fence)
            transfer.complete(CancellationException("GPU readback is closed"))
        }
        pending.clear()
        worker.shutdown()
    }
}
