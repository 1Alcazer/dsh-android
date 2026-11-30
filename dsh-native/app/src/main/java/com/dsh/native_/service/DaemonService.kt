package com.dsh.native_.service

import android.app.*
import android.content.*
import android.os.*
import com.dsh.native_.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.*

data class DaemonTask(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val command: String,
    val type: String = TYPE_INTERVAL,
    val intervalMs: Long = 0L,
    val cronExpr: String = "",
    var enabled: Boolean = true,
    var lastRun: Long = 0L,
    var nextRun: Long = 0L,
    var lastOutput: String = "",
    var lastExitCode: Int = -1,
    var status: String = STATUS_PENDING
) {
    val schedule: String
        get() = when (type.lowercase()) {
            TYPE_ONCE -> "once(${intervalMs}ms)"
            TYPE_CRON -> cronExpr.ifBlank { "hourly" }
            else -> "every(${intervalMs}ms)"
        }
    val output: String get() = lastOutput

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("command", command)
        put("type", type); put("intervalMs", intervalMs); put("cronExpr", cronExpr)
        put("enabled", enabled); put("lastRun", lastRun); put("nextRun", nextRun)
        put("lastOutput", lastOutput); put("lastExitCode", lastExitCode); put("status", status)
    }

    companion object {
        const val TYPE_ONCE = "once"
        const val TYPE_INTERVAL = "interval"
        const val TYPE_CRON = "cron"
        const val STATUS_PENDING = "pending"
        const val STATUS_RUNNING = "running"
        const val STATUS_PAUSED = "paused"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"

        fun fromJson(o: JSONObject) = DaemonTask(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name", "Task"),
            command = o.optString("command", ""),
            type = o.optString("type", TYPE_INTERVAL),
            intervalMs = o.optLong("intervalMs", 0L),
            cronExpr = o.optString("cronExpr", ""),
            enabled = o.optBoolean("enabled", true),
            lastRun = o.optLong("lastRun", 0L),
            nextRun = o.optLong("nextRun", 0L),
            lastOutput = o.optString("lastOutput", ""),
            lastExitCode = o.optInt("lastExitCode", -1),
            status = o.optString("status", STATUS_PENDING)
        )
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val svc = Intent(context, DaemonService::class.java).apply {
                this.action = DaemonService.ACTION_BOOT_RESCHEDULE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svc)
            else context.startService(svc)
        }
    }
}

class DaemonService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): DaemonService = this@DaemonService
    }

    private val binder = LocalBinder()
    private val tasks = ConcurrentHashMap<String, DaemonTask>()
    private val futures = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val lock = Any()
    private lateinit var scheduler: ScheduledExecutorService
    private lateinit var notifications: NotificationManager

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        scheduler = Executors.newScheduledThreadPool(2)
        notifications = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannels()
        loadTasks()
        rescheduleAll()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(FOREGROUND_ID, buildForegroundNotification())
        if (intent?.action == ACTION_BOOT_RESCHEDULE) {
            loadTasks()
            rescheduleAll()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        futures.values.forEach { it.cancel(false) }
        futures.clear()
        scheduler.shutdownNow()
        saveTasks()
        super.onDestroy()
    }

    fun addTask(task: DaemonTask): String {
        val t = if (task.id.isBlank()) task.copy(id = UUID.randomUUID().toString()) else task
        t.status = if (t.enabled) DaemonTask.STATUS_PENDING else DaemonTask.STATUS_PAUSED
        tasks[t.id] = t
        if (t.enabled) scheduleTask(t)
        saveTasks()
        updateForeground()
        return t.id
    }

    fun removeTask(id: String): Boolean {
        tasks.remove(id) ?: return false
        futures.remove(id)?.cancel(false)
        saveTasks()
        updateForeground()
        return true
    }

    fun listTasks(): List<DaemonTask> = tasks.values.sortedBy { it.nextRun }

    fun getTaskOutput(id: String): String? = tasks[id]?.lastOutput

    fun pauseTask(id: String) {
        val task = tasks[id] ?: return
        task.enabled = false
        task.status = DaemonTask.STATUS_PAUSED
        futures.remove(id)?.cancel(false)
        saveTasks()
        updateForeground()
    }

    fun resumeTask(id: String) {
        val task = tasks[id] ?: return
        task.enabled = true
        task.status = DaemonTask.STATUS_PENDING
        task.nextRun = 0L
        scheduleTask(task)
        saveTasks()
        updateForeground()
    }

    private fun rescheduleAll() {
        tasks.values.filter { it.enabled }.forEach { scheduleTask(it) }
        updateForeground()
    }

    private fun scheduleTask(task: DaemonTask) {
        futures.remove(task.id)?.cancel(false)
        if (!task.enabled || scheduler.isShutdown) return
        val now = System.currentTimeMillis()
        val target = if (task.nextRun > now) task.nextRun else computeNextRun(task, now)
        task.nextRun = target
        futures[task.id] = scheduler.schedule({ executeTask(task.id) }, (target - now).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    }

    private fun executeTask(taskId: String) {
        val task = tasks[taskId] ?: return
        if (!task.enabled) return
        task.status = DaemonTask.STATUS_RUNNING
        task.lastRun = System.currentTimeMillis()
        val (code, out) = runViaShellPool(task.command)
        task.lastExitCode = code
        task.lastOutput = out
        task.status = if (code == 0) DaemonTask.STATUS_COMPLETED else DaemonTask.STATUS_FAILED

        if (task.type.equals(DaemonTask.TYPE_ONCE, ignoreCase = true)) {
            task.enabled = false
            task.nextRun = 0L
            futures.remove(taskId)
        } else if (task.enabled) {
            task.nextRun = computeNextRun(task, System.currentTimeMillis())
            scheduleTask(task)
        }
        saveTasks()
        updateForeground()
        notifyResult(task)
    }

    private fun computeNextRun(task: DaemonTask, fromMs: Long): Long = when (task.type.lowercase()) {
        DaemonTask.TYPE_ONCE -> fromMs + task.intervalMs.coerceAtLeast(0L)
        DaemonTask.TYPE_CRON -> computeNextCron(task.cronExpr, fromMs)
        else -> fromMs + task.intervalMs.coerceAtLeast(1_000L)
    }

    private fun computeNextCron(expr: String, fromMs: Long): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = fromMs; set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        when (expr.trim().lowercase()) {
            "daily", "@daily" -> { cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.add(Calendar.DAY_OF_YEAR, 1) }
            "weekly", "@weekly" -> { cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.add(Calendar.WEEK_OF_YEAR, 1) }
            "hourly", "@hourly", "" -> { cal.set(Calendar.MINUTE, 0); cal.add(Calendar.HOUR_OF_DAY, 1) }
            else -> {
                val parts = expr.trim().split(Regex("\\s+"))
                val step = parts.firstOrNull()?.removePrefix("*/")?.toIntOrNull()
                if (parts.size == 5 && parts[0].startsWith("*/") && step != null && step > 0) cal.add(Calendar.MINUTE, step)
                else { cal.set(Calendar.MINUTE, 0); cal.add(Calendar.HOUR_OF_DAY, 1) }
            }
        }
        return cal.timeInMillis
    }

    private fun runViaShellPool(command: String): Pair<Int, String> {
        return runCatching {
            val res = com.dsh.native_.shell.ShellPool.getInstance(applicationContext).execute(command, 60_000L)
            val combined = buildString {
                if (res.stdout.isNotEmpty()) append(res.stdout)
                if (res.stderr.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(res.stderr)
                }
            }
            res.exitCode to combined
        }.getOrElse { e -> 1 to (e.message ?: "Execution error") }
    }

    private fun saveTasks() = synchronized(lock) {
        runCatching {
            val json = JSONArray().apply { tasks.values.forEach { put(it.toJson()) } }.toString(2)
            val target = File(filesDir, TASKS_FILE)
            val tmp = File(filesDir, "$TASKS_FILE.tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(target)) target.writeText(json)
        }
    }

    private fun loadTasks() = synchronized(lock) {
        val file = File(filesDir, TASKS_FILE)
        if (!file.exists()) return@synchronized
        runCatching {
            val arr = JSONArray(file.readText())
            tasks.clear()
            for (i in 0 until arr.length()) {
                val t = DaemonTask.fromJson(arr.getJSONObject(i))
                tasks[t.id] = t
            }
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_DAEMON, getString(R.string.daemon_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.daemon_channel_desc)
        })
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, getString(R.string.alert_channel_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = getString(R.string.alert_channel_desc)
        })
    }

    @Suppress("DEPRECATION")
    private fun notificationBuilder(channelId: String) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, channelId)
        else Notification.Builder(this)

    private fun buildForegroundNotification(): Notification = notificationBuilder(CHANNEL_DAEMON)
        .setContentTitle(getString(R.string.daemon_channel_name))
        .setContentText("${tasks.values.count { it.enabled }} active scheduled task(s)")
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setOngoing(true)
        .build()

    private fun updateForeground() {
        runCatching { notifications.notify(FOREGROUND_ID, buildForegroundNotification()) }
    }

    private fun notifyResult(task: DaemonTask) {
        val ok = task.lastExitCode == 0
        val preview = task.lastOutput.trim().take(180).ifEmpty { if (ok) "Completed" else "Exit code ${task.lastExitCode}" }
        val notif = notificationBuilder(CHANNEL_ALERTS)
            .setContentTitle("${task.name}: ${if (ok) "Completed" else "Failed (${task.lastExitCode})"}")
            .setContentText(preview)
            .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .build()
        runCatching { notifications.notify(task.id.hashCode(), notif) }
    }

    companion object {
        const val ACTION_BOOT_RESCHEDULE = "com.dsh.native_.ACTION_BOOT_RESCHEDULE"
        private const val CHANNEL_DAEMON = "dsh_daemon"
        private const val CHANNEL_ALERTS = "dsh_daemon_alerts"
        private const val FOREGROUND_ID = 2001
        private const val TASKS_FILE = "daemon_tasks.json"

        @Volatile
        var activeInstance: DaemonService? = null
            private set

        fun ensureStarted(context: Context) {
            if (activeInstance != null) return
            val i = Intent(context, DaemonService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
                else context.startService(i)
            }
        }

        fun listPersistedTasks(context: Context): List<DaemonTask> {
            activeInstance?.let { return it.listTasks() }
            val file = File(context.filesDir, TASKS_FILE)
            if (!file.exists()) return emptyList()
            return runCatching {
                val arr = JSONArray(file.readText())
                (0 until arr.length()).map { DaemonTask.fromJson(arr.getJSONObject(it)) }
            }.getOrDefault(emptyList())
        }
    }
}
