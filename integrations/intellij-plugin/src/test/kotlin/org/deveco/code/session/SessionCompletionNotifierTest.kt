package org.deveco.code.session

import com.intellij.notification.Notification
import com.intellij.notification.NotificationDisplayType
import com.intellij.notification.NotificationGroup
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.util.ui.UIUtil
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SharedAcpBackend

class SessionCompletionNotifierTest : LightPlatformTestCase() {

    override fun setUp() {
        super.setUp()
        val app = ApplicationManager.getApplication() as ComponentManagerImpl
        val realManager = app.getService(NotificationGroupManager::class.java)
        val sessionsGroup = NotificationGroup("DevEco Code Sessions", NotificationDisplayType.BALLOON, false)
        app.replaceServiceInstance(
            SharedAcpBackend::class.java,
            SharedAcpBackend(),
            testRootDisposable,
        )
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            AcpClientService::class.java,
            AcpClientService(getProject()),
            testRootDisposable,
        )
        app.replaceServiceInstance(
            NotificationGroupManager::class.java,
            object : NotificationGroupManager {
                override fun getNotificationGroup(groupId: String): NotificationGroup? = if (groupId ==
                    "DevEco Code Sessions"
                ) {
                    sessionsGroup
                } else {
                    realManager?.getNotificationGroup(groupId)
                }

                override fun isGroupRegistered(groupId: String): Boolean =
                    groupId == "DevEco Code Sessions" || realManager?.isGroupRegistered(groupId) == true

                override fun getRegisteredNotificationGroups(): Collection<NotificationGroup> =
                    realManager?.getRegisteredNotificationGroups().orEmpty() + sessionsGroup

                override fun isRegisteredNotificationId(notificationId: String): Boolean =
                    realManager?.isRegisteredNotificationId(notificationId) == true
            },
            testRootDisposable,
        )
    }

    fun testOneNotificationPerTurnAndClearExpiresIt() {
        val notifications = mutableListOf<Notification>()
        getProject().messageBus.connect(testRootDisposable).subscribe(
            Notifications.TOPIC,
            object : Notifications {
                override fun notify(notification: Notification) {
                    notifications += notification
                }
            },
        )
        val notifier = SessionCompletionNotifier(getProject())
        try {
            notifier.notifyCompleted("session-1", "activity-1")
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, notifications.size)
            assertFalse(notifications.single().isExpired)

            notifier.notifyCompleted("session-1", "activity-1")
            UIUtil.dispatchAllInvocationEvents()
            assertEquals("the same turn must notify at most once", 1, notifications.size)

            notifier.clear("session-1")
            UIUtil.dispatchAllInvocationEvents()
            assertTrue("reopening the session must expire the notice", notifications.single().isExpired)
        } finally {
            notifier.dispose()
        }
    }
}
