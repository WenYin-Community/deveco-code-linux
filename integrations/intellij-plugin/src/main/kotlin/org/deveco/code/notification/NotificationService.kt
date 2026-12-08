package org.deveco.code.notification

import com.intellij.DynamicBundle
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ProjectManagerListener
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.startup.StartupManager
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.BalloonLayoutImpl
import org.deveco.code.util.PluginStateFiles
import org.deveco.code.util.devecoStorageRoot
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.random.Random

class NotificationStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        NotificationService.instance().projectOpened(project)
    }
}

class NotificationService internal constructor(
    private val agreementFile: Path,
    private val store: NotificationStore,
    private val http: NotificationHttp,
    private val currentLanguage: () -> String = { DynamicBundle.getLocale().language },
    private val refreshInterval: Long = TimeUnit.MINUTES.toMillis(30),
    private val agreementStatus: () -> NotificationAgreement = StudioNotificationAgreement(agreementFile)::status,
) : Disposable {
    constructor() : this(
        devecoStorageRoot.resolve("state/product-agreement.json"),
        NotificationStore(PluginStateFiles.globalPath("notifications")),
        NotificationHttp(NotificationHttp::endpoint, lazy(NotificationHttp::installedVersion)::value),
    )

    private val worker = ScheduledThreadPoolExecutor(1, { task ->
        Thread(task, "DevEco notifications").apply { isDaemon = true }
    }).apply {
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        removeOnCancelPolicy = true
    }
    private val network = Executors.newSingleThreadExecutor { task ->
        Thread(task, "DevEco notification HTTP").apply { isDaemon = true }
    }
    private var watcher: WatchService? = null
    private var started = false
    private var agreementGeneration = 0L
    private var inFlight: Future<*>? = null
    private var scheduled: ScheduledFuture<*>? = null
    private var failures = 0
    private val dismissing = mutableSetOf<String>()
    private var balloons: NotificationBalloons? = null
    private var balloonLanguage: String? = null

    @Volatile private var language = currentLanguage()

    @Volatile private var disposed = false

    @Volatile private var agreement: NotificationAgreement? = null

    @Volatile internal var state = NotificationState()
        private set

    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ProjectManager.TOPIC,
            object : ProjectManagerListener {
                override fun projectClosed(project: Project) {
                    submit { checkAgreement() }
                    onEdt(::render)
                }
            },
        )
    }

    @Synchronized
    internal fun projectOpened(project: Project) {
        if (disposed) return
        if (!started) {
            started = true
            worker.execute { startWatching() }
            // Recheck local consent if a file-system notification was missed.
            worker.scheduleWithFixedDelay({ checkAgreement() }, 5L, 5L, TimeUnit.MINUTES)
        }
        worker.execute { checkAgreement(project) }
        StartupManager.getInstance(project).runAfterOpened { onEdt(::render) }
    }

    private fun startWatching() {
        val service = agreementFile.fileSystem.newWatchService()
        try {
            Files.createDirectories(agreementFile.parent).register(
                service,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_DELETE,
                StandardWatchEventKinds.ENTRY_MODIFY,
            )
        } catch (e: IOException) {
            service.close()
            log.warn("Could not watch the Studio agreement marker", e)
            return
        }
        synchronized(this) {
            if (disposed) {
                service.close()
                return
            }
            watcher = service
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                while (true) {
                    val key = service.take()
                    val changed = key.pollEvents().any {
                        it.kind() == StandardWatchEventKinds.OVERFLOW || it.context() == agreementFile.fileName
                    }
                    if (changed || !key.isValid) submit { checkAgreement() }
                    if (!key.reset()) break
                }
            } catch (_: ClosedWatchServiceException) {
                // Disposal closes the watcher and releases take().
            } finally {
                service.close()
            }
        }
    }

    private fun checkAgreement(openedProject: Project? = null) {
        if (disposed) return
        val project = openedProject?.takeUnless { it.isDisposed }
            ?: ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }
        val next = if (project != null) agreementStatus() else NotificationAgreement.NOT_SIGNED
        val nextLanguage = currentLanguage()
        if (language != nextLanguage) {
            language = nextLanguage
            publish(NotificationState())
        }
        if (disposed || agreement == next) return
        log.info("Notification agreement: ${agreement ?: "UNCHECKED"} -> $next")
        agreement = next
        agreementGeneration++
        scheduled?.cancel(false)
        inFlight?.cancel(true)
        inFlight = null
        if (next != NotificationAgreement.ACCEPTED) {
            publish(NotificationState())
            return
        }
        failures = 0
        refresh()
    }

    private fun refresh() {
        if (agreement != NotificationAgreement.ACCEPTED || inFlight != null) return
        val generation = agreementGeneration
        val requestedLanguage = language
        synchronized(this) {
            if (disposed) return
            inFlight = network.submit {
                val response = runCatching { http.fetch(requestedLanguage) }
                submit { completeRefresh(generation, requestedLanguage, response) }
            }
        }
    }

    private fun completeRefresh(generation: Long, requestedLanguage: String, response: Result<NotificationResponse>) {
        if (disposed || agreementGeneration != generation) return
        inFlight = null
        try {
            val parsed = response.getOrThrow()
            if (requestedLanguage == language) {
                publish(NotificationState(parsed.unread(store.loadReadIds()), requestedLanguage))
            }
            failures = 0
        } catch (_: Exception) {
            failures++
        }
        val delay = if (failures == 0) {
            refreshInterval
        } else {
            val delay = (30000L * (1L shl (failures - 1).coerceAtMost(4))).coerceAtMost(300000L)
            (delay * Random.nextDouble(0.8, 1.2)).toLong().coerceAtMost(300000L)
        }
        synchronized(this) {
            if (disposed) return
            scheduled = worker.schedule({
                checkAgreement()
                refresh()
            }, delay, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    private fun dismiss(notificationId: String) {
        if (disposed || agreement != NotificationAgreement.ACCEPTED || !dismissing.add(notificationId)) return
        onEdt(::render)
        worker.execute {
            try {
                if (agreement == NotificationAgreement.ACCEPTED) {
                    val readIds = store.markRead(notificationId)
                    publish(state.copy(unread = state.unread.filterKeys { it !in readIds }))
                }
            } catch (_: Exception) {
                // Keep the notification unread if the dismissal could not be saved.
            } finally {
                onEdt {
                    dismissing.remove(notificationId)
                    render()
                }
            }
        }
    }

    private fun publish(next: NotificationState) {
        if (disposed) return
        state = next
        onEdt(::render)
    }

    private fun render() {
        val currentLanguage = currentLanguage()
        if (language != currentLanguage) submit { checkAgreement() }
        if (balloonLanguage != currentLanguage) {
            balloons?.detach()
            balloons = null
            balloonLanguage = currentLanguage
        }
        if (agreement != NotificationAgreement.ACCEPTED) {
            balloons?.detach()
            balloons = null
            return
        }
        val snapshot = state
        val unread = if (snapshot.language == currentLanguage) {
            snapshot.unread.filterKeys { it !in dismissing }
        } else {
            emptyMap()
        }
        val windows = WindowManager.getInstance()
        val frames = ProjectManager.getInstance().openProjects
            .filter { !it.isDisposed }
            .mapNotNull { windows.getIdeFrame(it) }
            .filter { it.balloonLayout is BalloonLayoutImpl }
        val current = balloons
        if (unread.isNotEmpty() && current != null && current.frame in frames) {
            current.show(unread)
            return
        }
        current?.detach()
        balloons = null
        if (unread.isEmpty()) return

        val focused = IdeFocusManager.getGlobalInstance().lastFocusedFrame
        val frame = focused?.takeIf { it in frames } ?: frames.firstOrNull() ?: return
        val layout = frame.balloonLayout as? BalloonLayoutImpl ?: return
        balloons = NotificationBalloons(frame, layout, ::dismiss) { onEdt(::render) }.apply { show(unread) }
    }

    private fun onEdt(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater { if (!disposed) action() }
    }

    @Synchronized
    private fun submit(action: () -> Unit) {
        if (!disposed) worker.execute(action)
    }

    @Synchronized
    override fun dispose() {
        disposed = true
        watcher?.close()
        http.cancel()
        network.shutdownNow()
        // Let close actions already queued finish writing the read state.
        worker.shutdown()
        SwingUtilities.invokeLater {
            balloons?.detach()
            balloons = null
        }
    }

    companion object {
        private val log = logger<NotificationService>()

        fun instance(): NotificationService =
            ApplicationManager.getApplication().getService(NotificationService::class.java)
    }
}
