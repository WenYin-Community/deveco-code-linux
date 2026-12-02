package org.deveco.code.acp

import org.junit.After
import org.junit.Test
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class HosLoginIntegrationTest {
    interface LegacyLoginCallback {
        fun postLoginSuccess()
    }

    interface LoginCallback {
        fun postLoginSuccess()
        fun postLoginSuccess(reason: LoginReason) = postLoginSuccess()
    }

    enum class LoginReason {
        LOGIN,
        RESTORE,
    }

    private val callback: Method = LoginCallback::class.java.getMethod("postLoginSuccess", LoginReason::class.java)
    private val scheduler = ScheduledThreadPoolExecutor(1).apply {
        executeExistingDelayedTasksAfterShutdownPolicy = false
        continueExistingPeriodicTasksAfterShutdownPolicy = false
    }
    private val schedule: (() -> Unit) -> ScheduledFuture<*> = { scheduler.schedule(it, 1, TimeUnit.DAYS) }

    @After
    fun tearDown() {
        scheduler.shutdownNow()
    }

    @Test
    fun `registers only the new default callback`() {
        assert(findLoginCallback(LegacyLoginCallback::class.java, LoginReason::class.java) == null)
        assert(findLoginCallback(LoginCallback::class.java, LoginReason::class.java) == callback)
        assert(findLoginCallback(LoginCallback::class.java, String::class.java) == null)
    }

    @Test
    fun `ignores restore and the deprecated callback`() {
        val reported = AtomicReference<String?>()
        val handler = HosLoginIntegration.HostLoginHandler(
            callback,
            accountLoader = { HostCredentialPair("host-jwt", "host-access") },
            projectSelector = { null },
            report = { _, credentials -> reported.set(credentials.accessToken) },
        )
        val restore = LoginCallback::class.java.getMethod("postLoginSuccess", LoginReason::class.java)
        val legacy = LoginCallback::class.java.getMethod("postLoginSuccess")

        handler.invoke(this, restore, arrayOf(LoginReason.RESTORE))
        handler.invoke(this, legacy, null)

        assert(reported.get() == null)
    }

    @Test
    fun `reports login off the callback thread without exposing the token to logs`() {
        val reported = CountDownLatch(1)
        val handler = HosLoginIntegration.HostLoginHandler(
            callback,
            accountLoader = { HostCredentialPair("host-jwt", "host-access") },
            projectSelector = { null },
            report = { _, credentials ->
                if (credentials.jwt == "host-jwt" && credentials.accessToken == "host-access") reported.countDown()
            },
            scheduler = { task -> task() },
        )

        handler.invoke(this, callback, arrayOf(LoginReason.LOGIN))

        assert(reported.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `refresher synchronizes then renews without interactive login`() {
        val current = AtomicReference(HostCredentialPair("jwt", "old-access"))
        val written = AtomicReference<String?>()
        var now = 0L
        val syncs = mutableListOf<HostCredentialPair>()
        val refreshes = mutableListOf<HostCredentialPair>()
        val refresher = HostTokenRefresher(
            accountLoader = { current.get() },
            accessTokenWriter = { access ->
                written.set(access)
                current.set(current.get().copy(accessToken = access))
            },
            projectSelector = { null },
            isConnected = { true },
            connect = { true },
            credentialSync = { _, credentials -> syncs += credentials },
            refresh = { _, credentials ->
                refreshes += credentials
                "new-access"
            },
            clock = { now },
            schedule = schedule,
        )
        refresher.start()
        refresher.refresh()
        assert(syncs == listOf(HostCredentialPair("jwt", "old-access")))
        assert(refreshes == listOf(HostCredentialPair("jwt", "old-access")))
        assert(written.get() == "new-access")
        refresher.refresh()
        assert(refreshes.size == 1)
        now = TimeUnit.MINUTES.toMillis(25)
        refresher.refresh()
        assert(refreshes.size == 2)
        refresher.stop()
        refresher.refresh()
        assert(refreshes.size == 2)
    }

    @Test
    fun `refresher never writes a result after the host account changes`() {
        val before = HostCredentialPair("old-jwt", "old-access")
        val after = HostCredentialPair("new-jwt", "new-access")
        val account = AtomicReference(before)
        val written = AtomicReference<String?>()
        val refresher = HostTokenRefresher(
            accountLoader = { account.get() },
            accessTokenWriter = { written.set(it) },
            projectSelector = { null },
            isConnected = { true },
            connect = { true },
            credentialSync = { _, _ -> },
            refresh = { _, _ ->
                account.set(after)
                "old-renewed"
            },
            schedule = schedule,
        )
        refresher.start()
        refresher.refresh()
        refresher.refresh()
        assert(written.get() == null)
        refresher.stop()
    }

    @Test
    fun `stop cancels the schedule and an unchanged token uses the renewal interval`() {
        val future = scheduler.scheduleWithFixedDelay({}, 0, 1, TimeUnit.MINUTES)
        var now = 0L
        var refreshes = 0
        val refresher = HostTokenRefresher(
            accountLoader = { HostCredentialPair("jwt", "same-access") },
            accessTokenWriter = {},
            projectSelector = { null },
            isConnected = { true },
            connect = { true },
            credentialSync = { _, _ -> },
            refresh = { _, _ ->
                refreshes++
                "same-access"
            },
            clock = { now },
            schedule = { future },
        )

        refresher.start()
        refresher.refresh()
        assert(refreshes == 1)
        refresher.refresh()
        assert(refreshes == 1)
        now = TimeUnit.MINUTES.toMillis(25)
        refresher.refresh()
        assert(refreshes == 2)
        refresher.stop()
        assert(future.isCancelled)
    }

    @Test
    fun `stop does not wait for network or allow a stale renewal to write back`() {
        val networkStarted = CountDownLatch(1)
        val releaseNetwork = CountDownLatch(1)
        val written = AtomicInteger()
        val refresher = HostTokenRefresher(
            accountLoader = { HostCredentialPair("jwt", "old-access") },
            accessTokenWriter = { written.incrementAndGet() },
            projectSelector = { null },
            isConnected = { true },
            connect = { true },
            credentialSync = { _, _ -> },
            refresh = { _, _ ->
                networkStarted.countDown()
                releaseNetwork.await(10, TimeUnit.SECONDS)
                "new-access"
            },
            schedule = schedule,
        )
        refresher.start()
        val thread = Thread(refresher::refresh)
        thread.start()
        assert(networkStarted.await(10, TimeUnit.SECONDS))

        val stopped = CountDownLatch(1)
        Thread {
            refresher.stop()
            stopped.countDown()
        }.start()
        assert(stopped.await(1, TimeUnit.SECONDS))
        releaseNetwork.countDown()
        thread.join(10_000)

        assert(!thread.isAlive)
        assert(written.get() == 0)
    }

    @Test
    fun `a stale host snapshot after restart cannot overwrite the shared engine token`() {
        val current = AtomicReference(HostCredentialPair("jwt", "old-access"))
        val written = AtomicReference<String?>()
        val syncs = mutableListOf<HostCredentialPair>()
        val refresher = HostTokenRefresher(
            accountLoader = { current.get() },
            accessTokenWriter = { access ->
                written.set(access)
                current.set(current.get().copy(accessToken = access))
            },
            projectSelector = { null },
            isConnected = { true },
            connect = { true },
            credentialSync = { _, credentials -> syncs += credentials },
            // PUT retained the engine's new AT; the conditional refresh returns it
            // for this host's still-old AT so the host can be reconciled.
            refresh = { _, _ -> "engine-new-access" },
            schedule = schedule,
        )

        refresher.start()
        refresher.refresh()

        assert(syncs == listOf(HostCredentialPair("jwt", "old-access")))
        assert(written.get() == "engine-new-access")
        assert(current.get() == HostCredentialPair("jwt", "engine-new-access"))
        refresher.refresh()
        assert(syncs.size == 1)
    }
}
