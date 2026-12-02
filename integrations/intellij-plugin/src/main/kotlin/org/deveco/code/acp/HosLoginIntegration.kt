package org.deveco.code.acp

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.util.concurrency.AppExecutorUtil
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class HostCredentialPair(val jwt: String, val accessToken: String)

private fun hostAccount(): Any = Class.forName(
    "com.huawei.deveco.common.bean.LoginAccount",
    true,
    HosLoginIntegration::class.java.classLoader,
).getMethod("getInstance").invoke(null)

private fun loadHostCredentials(): HostCredentialPair? {
    val account = hostAccount()
    val jwt = account.javaClass.getMethod("getToken").invoke(account) as? String
    val accessToken = account.javaClass.getMethod("getAccessToken").invoke(account) as? String
    return if (jwt.isNullOrBlank() || accessToken.isNullOrBlank()) null else HostCredentialPair(jwt, accessToken)
}

private fun updateHostAccessToken(accessToken: String) {
    val account = hostAccount()
    account.javaClass.getMethod("setAccessToken", String::class.java).invoke(account, accessToken)
}

class HosLoginIntegration :
    AppLifecycleListener,
    DynamicPluginListener {
    override fun appFrameCreated(commandLineArgs: List<String>) {
        registerSafely()
    }

    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        if (PluginManagerCore.getPluginByClassName(HosLoginIntegration::class.java.name) !=
            pluginDescriptor.pluginId
        ) {
            return
        }
        registerSafely()
    }

    override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        if (PluginManagerCore.getPluginByClassName(HosLoginIntegration::class.java.name) !=
            pluginDescriptor.pluginId
        ) {
            return
        }
        registered.set(false)
        hostRefresher.stop()
        hostProxy?.let { proxy ->
            ExtensionPointName.create<Any>(LOGIN_EXTENSION_POINT).point.unregisterExtension(proxy)
            hostProxy = null
        }
    }

    private fun registerSafely() {
        if (!registered.compareAndSet(false, true)) return
        try {
            register()
            hostRefresher.start()
        } catch (e: Throwable) {
            registered.set(false)
            log.warn("Could not register the DevEco Studio login integration", e)
        }
    }

    private fun register() {
        val activity = Class.forName(LOGIN_ACTIVITY, false, javaClass.classLoader)
        val reason = Class.forName(POST_LOGIN_REASON, false, javaClass.classLoader)
        val method = findLoginCallback(activity, reason) ?: return
        val proxy = Proxy.newProxyInstance(
            activity.classLoader,
            arrayOf(activity),
            HostLoginHandler(method),
        )

        val point = ExtensionPointName.create<Any>(LOGIN_EXTENSION_POINT)
        point.point.registerExtension(proxy, ApplicationManager.getApplication())
        hostProxy = proxy
    }

    internal class HostLoginHandler(
        private val callback: Method,
        private val accountLoader: () -> HostCredentialPair? = ::loadHostCredentials,
        private val projectSelector: () -> Project? = {
            ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed && it.basePath != null }
        },
        private val report: (Project, HostCredentialPair) -> Unit = { project, credentials ->
            val service = project.getService(AcpClientService::class.java)
            if (!service.connect()) throw IllegalStateException("Shared DevEco engine is unavailable")
            service.reportHostLogin(credentials.jwt, credentials.accessToken)
        },
        private val scheduler: (() -> Unit) -> Unit = { task ->
            ApplicationManager.getApplication().executeOnPooledThread(task)
        },
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "toString" -> "DevEco Code host login listener"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
            if (method != callback || args?.singleOrNull()?.toString() != LOGIN) return null
            try {
                val credentials = accountLoader()
                if (credentials == null) {
                    log.warn("DevEco Studio login notification did not contain credentials")
                    return null
                }
                scheduler {
                    try {
                        val project = projectSelector()
                        if (project == null) {
                            log.warn("DevEco Studio login was not reported because no project is open")
                            return@scheduler
                        }
                        report(project, credentials)
                    } catch (e: Throwable) {
                        log.warn("DevEco Studio login synchronization or reporting failed", e)
                    }
                }
            } catch (e: Throwable) {
                log.warn("Could not read the DevEco Studio login result", e)
            }
            return null
        }
    }

    private companion object {
        private val log = Logger.getInstance(HosLoginIntegration::class.java)
        private val registered = AtomicBoolean(false)
        private val hostRefresher = HostTokenRefresher()
        private var hostProxy: Any? = null
        private const val LOGIN_ACTIVITY = "com.huawei.deveco.hos.login.extension.LoginActivity"
        private const val POST_LOGIN_REASON = "com.huawei.deveco.hos.login.extension.PostLoginReason"
        private const val LOGIN_EXTENSION_POINT = "com.huawei.postLoginSuccess"
        private const val LOGIN = "LOGIN"
    }
}

internal class HostTokenRefresher(
    private val accountLoader: () -> HostCredentialPair? = ::loadHostCredentials,
    private val accessTokenWriter: (String) -> Unit = ::updateHostAccessToken,
    private val projectSelector: () -> Project? = {
        ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed && it.basePath != null }
    },
    private val isConnected: (Project) -> Boolean = { project ->
        project.getService(AcpClientService::class.java).connectionState() == SharedAcpBackend.ConnectionState.READY
    },
    private val connect: (
        Project,
    ) -> Boolean = { project -> project.getService(AcpClientService::class.java).connect() },
    private val credentialSync: (Project, HostCredentialPair) -> Unit = { project, credentials ->
        project.getService(AcpClientService::class.java).syncHostCredentials(credentials.jwt, credentials.accessToken)
    },
    private val refresh: (Project, HostCredentialPair) -> String? = { project, credentials ->
        project.getService(AcpClientService::class.java).refreshHostToken(credentials.jwt, credentials.accessToken)
    },
    private val clock: () -> Long = System::currentTimeMillis,
    private val schedule: (() -> Unit) -> ScheduledFuture<*> = { task ->
        AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
            task,
            0,
            1,
            TimeUnit.MINUTES,
        )
    },
) {
    private var scheduled: ScheduledFuture<*>? = null
    private val refreshing = AtomicBoolean(false)
    private val generation = AtomicLong(0)

    @Volatile
    private var lastCredentials: HostCredentialPair? = null

    @Volatile
    private var nextRefreshAt = 0L

    @Volatile
    private var running = false

    @Synchronized
    fun start() {
        if (running) return
        generation.incrementAndGet()
        running = true
        scheduled = schedule {
            runCatching { refresh() }.onFailure { log.warn("DevEco Studio credential synchronization failed", it) }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        generation.incrementAndGet()
        scheduled?.cancel(true)
        scheduled = null
        lastCredentials = null
        nextRefreshAt = 0L
    }

    internal fun refresh() {
        if (!running) return
        val currentGeneration = generation.get()
        if (!refreshing.compareAndSet(false, true)) return
        try {
            refresh(currentGeneration)
        } finally {
            refreshing.set(false)
        }
    }

    private fun refresh(currentGeneration: Long) {
        if (!isCurrent(currentGeneration)) return
        val current = accountLoader() ?: return
        val project = projectSelector() ?: return
        if (!isConnected(project) || !connect(project)) return
        if (!isCurrent(currentGeneration)) return
        val previous = lastCredentials
        if (current != previous) {
            credentialSync(project, current)
            if (!isCurrent(currentGeneration)) return
            val accessToken = refresh(project, current)
            if (!isCurrent(currentGeneration) || accountLoader() != current) return
            if (accessToken == null) {
                updateCredentials(currentGeneration, current, 0L)
                return
            }
            if (accessToken == current.accessToken) {
                updateCredentials(currentGeneration, current, clock() + TimeUnit.MINUTES.toMillis(25))
                return
            }
            writeAccessToken(currentGeneration, current, accessToken)
            return
        }
        if (clock() < nextRefreshAt) return
        val accessToken = refresh(project, previous) ?: return
        if (!isCurrent(currentGeneration) || accountLoader() != previous) return
        writeAccessToken(currentGeneration, previous, accessToken)
    }

    @Synchronized
    private fun updateCredentials(currentGeneration: Long, credentials: HostCredentialPair, refreshAt: Long) {
        if (!isCurrent(currentGeneration)) return
        lastCredentials = credentials
        nextRefreshAt = refreshAt
    }

    @Synchronized
    private fun writeAccessToken(currentGeneration: Long, previous: HostCredentialPair, accessToken: String) {
        if (!isCurrent(currentGeneration)) return
        accessTokenWriter(accessToken)
        updateCredentials(
            currentGeneration,
            previous.copy(accessToken = accessToken),
            clock() + TimeUnit.MINUTES.toMillis(25),
        )
    }

    private fun isCurrent(currentGeneration: Long) = running && generation.get() == currentGeneration

    private companion object {
        private val log = Logger.getInstance(HostTokenRefresher::class.java)
    }
}

internal fun findLoginCallback(activity: Class<*>, reason: Class<*>): Method? = activity.methods.singleOrNull {
    it.name == "postLoginSuccess" && it.parameterTypes.contentEquals(arrayOf(reason)) && it.isDefault
}
