package com.dsh.native_.shell

import android.content.Context
import android.util.Log
import java.util.PriorityQueue
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class Priority { HIGH, NORMAL, LOW }

data class PoolStats(
    val totalCreated: Int,
    val totalExecutions: Long,
    val avgExecutionTimeMs: Double,
    val poolSize: Int,
    val availableShells: Int,
    val activeShells: Int
)

/**
 * Thread-safe pool of pre-warmed [NativeShell] processes for instant command execution.
 * Supports priority-based allocation, health tracking, and single-thread background replenishment.
 */
class ShellPool private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val stateLock = Any()
    private val allocLock = ReentrantLock()
    private val replenishLock = ReentrantLock()
    private val replenishCondition: Condition = replenishLock.newCondition()

    private class Waiter(val priority: Priority, val seq: Long, val condition: Condition) : Comparable<Waiter> {
        override fun compareTo(other: Waiter): Int =
            priority.ordinal.compareTo(other.priority.ordinal).let { if (it != 0) it else seq.compareTo(other.seq) }
    }

    private val waiters = PriorityQueue<Waiter>()
    private val waiterSeq = AtomicLong(0L)
    private val activeShells = ConcurrentHashMap.newKeySet<NativeShell>()
    private val totalCreated = AtomicInteger(0)
    private val totalExecutions = AtomicLong(0L)
    private val totalExecutionTimeNs = AtomicLong(0L)
    private val running = AtomicBoolean(false)

    @Volatile private var targetPoolSize: Int = DEFAULT_POOL_SIZE
    @Volatile private var workingDir: String = appContext.filesDir.absolutePath
    @Volatile private var env: Map<String, String> = emptyMap()
    @Volatile private var pool: ArrayBlockingQueue<NativeShell> = ArrayBlockingQueue(DEFAULT_POOL_SIZE)
    private var replenishPending = false
    private var replenishThread: Thread? = null

    fun init(poolSize: Int = DEFAULT_POOL_SIZE, workingDir: String, env: Map<String, String>) {
        require(poolSize > 0) { "poolSize must be > 0, got $poolSize" }
        synchronized(stateLock) {
            if (running.get()) shutdown()
            this.targetPoolSize = poolSize
            this.workingDir = workingDir
            this.env = env.toMap()
            allocLock.withLock { pool = ArrayBlockingQueue(poolSize) }
            running.set(true)
            replenishThread = Thread(::replenishLoop, "ShellPool-Replenisher").apply {
                isDaemon = true
                start()
            }
        }
        signalReplenish()
    }

    @JvmOverloads
    fun acquire(timeoutMs: Long = DEFAULT_ACQUIRE_TIMEOUT_MS, priority: Priority = Priority.NORMAL): NativeShell {
        check(running.get()) { "ShellPool is not initialized or has been shut down" }
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        var waiter: Waiter? = null

        allocLock.withLock {
            try {
                while (true) {
                    check(running.get()) { "ShellPool has been shut down" }
                    val canTake = waiter?.let { waiters.peek() === it }
                        ?: (waiters.isEmpty() || waiters.peek()!!.priority.ordinal > priority.ordinal)
                    if (canTake) {
                        pollHealthyShellLocked()?.let { shell ->
                            waiter?.let { waiters.remove(it) }
                            activeShells.add(shell)
                            return shell
                        }
                    }
                    if (remainingNanos <= 0L) {
                        throw TimeoutException("Timed out waiting ${timeoutMs}ms for shell (priority=$priority)")
                    }
                    if (waiter == null) {
                        waiter = Waiter(priority, waiterSeq.incrementAndGet(), allocLock.newCondition()).also {
                            waiters.add(it)
                        }
                        signalReplenish()
                    }
                    remainingNanos = waiter.condition.awaitNanos(remainingNanos)
                }
            } finally {
                waiter?.let {
                    waiters.remove(it)
                    if (pool.isNotEmpty()) waiters.peek()?.condition?.signal()
                }
            }
        }
    }

    fun release(shell: NativeShell) = releaseInternal(shell, errored = false)

    private fun releaseInternal(shell: NativeShell, errored: Boolean) {
        if (!activeShells.remove(shell)) return
        if (!running.get() || errored || !shell.isAlive()) {
            destroyQuietly(shell)
            signalReplenish()
            return
        }
        var accepted = false
        allocLock.withLock {
            if (running.get() && (activeShells.size + pool.size) < targetPoolSize) {
                accepted = pool.offer(shell)
                if (accepted) waiters.peek()?.condition?.signal()
            }
        }
        if (!accepted) destroyQuietly(shell)
        if (running.get() && (activeShells.size + pool.size) < targetPoolSize) signalReplenish()
    }

    @JvmOverloads
    fun execute(
        command: String,
        timeoutMs: Long = DEFAULT_EXECUTE_TIMEOUT_MS,
        priority: Priority = Priority.NORMAL
    ): ShellResult {
        val shell = acquire(minOf(timeoutMs, DEFAULT_ACQUIRE_TIMEOUT_MS).coerceAtLeast(1L), priority)
        var errored = false
        val startNs = System.nanoTime()
        return try {
            shell.execute(command, timeoutMs)
        } catch (t: Throwable) {
            errored = true
            throw t
        } finally {
            totalExecutionTimeNs.addAndGet(System.nanoTime() - startNs)
            totalExecutions.incrementAndGet()
            releaseInternal(shell, errored)
        }
    }

    @JvmOverloads
    fun executeParallel(
        commands: List<String>,
        timeoutMs: Long = DEFAULT_EXECUTE_TIMEOUT_MS,
        priority: Priority = Priority.NORMAL
    ): List<ShellResult> {
        if (commands.isEmpty()) return emptyList()
        val executor = Executors.newFixedThreadPool(minOf(commands.size, targetPoolSize.coerceAtLeast(1)))
        return try {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
            val futures = commands.map { cmd -> executor.submit(Callable { execute(cmd, timeoutMs, priority) }) }
            futures.map { future ->
                val remainingMs = TimeUnit.NANOSECONDS.toMillis((deadlineNs - System.nanoTime()).coerceAtLeast(0L))
                future.get(remainingMs, TimeUnit.MILLISECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    fun resize(newSize: Int) {
        require(newSize > 0) { "newSize must be > 0, got $newSize" }
        synchronized(stateLock) {
            targetPoolSize = newSize
            allocLock.withLock {
                val updated = ArrayBlockingQueue<NativeShell>(newSize)
                while (updated.size < newSize) {
                    val shell = pool.poll() ?: break
                    if (shell.isAlive()) updated.offer(shell) else destroyQuietly(shell)
                }
                drainAndDestroy(pool)
                pool = updated
                if (pool.isNotEmpty()) waiters.peek()?.condition?.signal()
            }
        }
        signalReplenish()
    }

    fun shutdown() {
        val threadToJoin: Thread?
        synchronized(stateLock) {
            if (!running.getAndSet(false)) return
            threadToJoin = replenishThread
            replenishThread = null
        }
        signalReplenish()
        threadToJoin?.interrupt()
        allocLock.withLock {
            waiters.forEach { it.condition.signalAll() }
            drainAndDestroy(pool)
            activeShells.toList().forEach { shell -> if (activeShells.remove(shell)) destroyQuietly(shell) }
        }
        runCatching { threadToJoin?.join(1_000L) }
    }

    fun getStats(): PoolStats {
        val executions = totalExecutions.get()
        val avgMs = if (executions == 0L) 0.0 else (totalExecutionTimeNs.get() / 1_000_000.0) / executions
        return PoolStats(
            totalCreated = totalCreated.get(),
            totalExecutions = executions,
            avgExecutionTimeMs = avgMs,
            poolSize = targetPoolSize,
            availableShells = pool.size,
            activeShells = activeShells.size
        )
    }

    fun getWaiterCount(): Int = allocLock.withLock { waiters.size }

    fun exec(command: String): ShellResult = execute(command)

    private fun replenishLoop() {
        while (running.get()) {
            try {
                for (shell in pool) {
                    if (!shell.isAlive() && pool.remove(shell)) destroyQuietly(shell)
                }
                while (running.get() && (activeShells.size + pool.size) < targetPoolSize) {
                    val shell = createAndStartShell() ?: break
                    var added = false
                    allocLock.withLock {
                        if (running.get() && (activeShells.size + pool.size) < targetPoolSize) {
                            added = pool.offer(shell)
                            if (added) waiters.peek()?.condition?.signal()
                        }
                    }
                    if (!added) destroyQuietly(shell)
                }
                replenishLock.withLock {
                    if (running.get() && !replenishPending) {
                        replenishCondition.await(HEALTH_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)
                    }
                    replenishPending = false
                }
            } catch (_: InterruptedException) {
                if (!running.get()) break
            } catch (t: Throwable) {
                Log.e(TAG, "Replenishment loop error", t)
            }
        }
    }

    private fun pollHealthyShellLocked(): NativeShell? {
        while (true) {
            val shell = pool.poll() ?: return null
            if (shell.isAlive()) return shell
            destroyQuietly(shell)
            signalReplenish()
        }
    }

    private fun createAndStartShell(): NativeShell? = try {
        NativeShell(workingDir, env).also {
            it.start()
            totalCreated.incrementAndGet()
        }
    } catch (t: Throwable) {
        Log.e(TAG, "Failed to start NativeShell", t)
        null
    }

    private fun drainAndDestroy(queue: ArrayBlockingQueue<NativeShell>) {
        while (true) {
            destroyQuietly(queue.poll() ?: break)
        }
    }

    private fun destroyQuietly(shell: NativeShell) {
        runCatching { shell.destroy() }
    }

    private fun signalReplenish() {
        replenishLock.withLock {
            replenishPending = true
            replenishCondition.signalAll()
        }
    }

    companion object {
        private const val TAG = "ShellPool"
        private const val DEFAULT_POOL_SIZE = 4
        private const val DEFAULT_ACQUIRE_TIMEOUT_MS = 5_000L
        private const val DEFAULT_EXECUTE_TIMEOUT_MS = 30_000L
        private const val HEALTH_CHECK_INTERVAL_MS = 10_000L

        @Volatile
        private var instance: ShellPool? = null

        fun getInstance(context: Context): ShellPool =
            instance ?: synchronized(this) {
                instance ?: ShellPool(context.applicationContext).also { instance = it }
            }
    }
}
