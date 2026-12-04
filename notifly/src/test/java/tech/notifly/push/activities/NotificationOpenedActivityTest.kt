package tech.notifly.push.activities

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.appcompat.R
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tech.notifly.Notifly
import tech.notifly.application.ApplicationEntryAction
import tech.notifly.application.IApplicationService
import tech.notifly.push.PushNotificationManager
import tech.notifly.push.impl.PushNotification
import tech.notifly.push.interfaces.IPushClickURLHandler
import tech.notifly.push.interfaces.IPushNotification
import tech.notifly.services.NotiflyServiceProvider
import tech.notifly.utils.NotiflyLogUtil

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationOpenedActivityTest {
    private val url = Uri.parse("https://example.invalid/event?country=KR")
    private val applicationService = mockk<IApplicationService>(relaxed = true)
    private val notification =
        PushNotification(
            campaignId = "campaign",
            androidNotificationId = 123,
            notiflyMessageId = "message",
            url = url.toString(),
            sentTime = 0,
            ttl = 60,
            customData = hashMapOf("country" to "KR"),
            rawPayload = "{}",
        )

    @Before
    fun setUp() {
        mockkObject(Notifly, NotiflyLogUtil, PushNotificationManager)
        every { Notifly.initializeWithContext(any()) } returns true
        every { NotiflyLogUtil.logEventNonBlocking(any(), any(), any(), any(), any()) } just Runs
        every { PushNotificationManager.notificationOpened(any()) } just Runs
        NotiflyServiceProvider.register(IApplicationService::class.java, applicationService)
    }

    @After
    fun tearDown() {
        Notifly.setPushClickURLHandler(null)
        NotiflyServiceProvider.unregister(IApplicationService::class.java)
        unmockkAll()
    }

    @Test
    fun acceptedUrlSkipsDefaultOpeningAndKeepsClickTracking() {
        var callbackCount = 0
        val expectedUrl = url
        val expectedNotification = notification
        Notifly.setPushClickURLHandler(
            object : IPushClickURLHandler {
                override fun handleURL(
                    url: Uri,
                    notification: IPushNotification,
                ): Boolean {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    assertEquals(expectedUrl, url)
                    assertEquals(expectedNotification, notification)
                    callbackCount++
                    return true
                }
            },
        )

        val activity = openNotification()

        assertEquals(1, callbackCount)
        assertNull(shadowOf(activity).nextStartedActivity)
        verify { applicationService.entryState = ApplicationEntryAction.NOTIFICATION_CLICK }
        verifyClickTracked(activity)
    }

    @Test
    fun declinedUrlUsesDefaultOpening() {
        Notifly.setPushClickURLHandler { _, _ -> false }

        val activity = openNotification()

        assertEquals(url, shadowOf(activity).nextStartedActivity?.data)
        verifyClickTracked(activity)
    }

    @Test
    fun clearedHandlerUsesDefaultOpening() {
        Notifly.setPushClickURLHandler { _, _ -> throw AssertionError("Handler was cleared") }
        Notifly.setPushClickURLHandler(null)

        val activity = openNotification()

        assertEquals(url, shadowOf(activity).nextStartedActivity?.data)
        verifyClickTracked(activity)
    }

    @Test
    fun handlerExceptionUsesDefaultOpening() {
        Notifly.setPushClickURLHandler { _, _ -> error("Handler failed") }

        val activity = openNotification()

        assertEquals(url, shadowOf(activity).nextStartedActivity?.data)
        verifyClickTracked(activity)
    }

    @Test
    fun missingUrlStillTracksWithoutCallingTheHandler() {
        Notifly.setPushClickURLHandler { _, _ -> throw AssertionError("The push has no URL") }

        val activity = openNotification(notification.copy(url = null))

        verifyClickTracked(activity)
    }

    @Test
    fun malformedUrlStillTracksWithoutCallingTheHandler() {
        Notifly.setPushClickURLHandler { _, _ -> throw AssertionError("The URL is malformed") }

        val activity = openNotification(notification.copy(url = "www.wirebarley.com?redirect=https://example.com"))

        assertNull(shadowOf(activity).nextStartedActivity)
        verifyClickTracked(activity)
    }

    @Test
    fun unsubscribeOpensItsUrlWithoutInvokingTheHandlerOrTrackingAClick() {
        val unsubscribeUrl = Uri.parse("https://example.invalid/unsubscribe")
        Notifly.setPushClickURLHandler { _, _ -> throw AssertionError("This is an unsubscribe action") }

        val activity = openNotification(unsubscribeUrl = unsubscribeUrl)

        assertEquals(unsubscribeUrl, shadowOf(activity).nextStartedActivity?.data)
        verify(exactly = 0) { NotiflyLogUtil.logEventNonBlocking(any(), "push_click", any(), any(), any()) }
        verify(exactly = 0) { PushNotificationManager.notificationOpened(any()) }
    }

    private fun openNotification(
        data: PushNotification = notification,
        unsubscribeUrl: Uri? = null,
    ): NotificationOpenedActivity {
        val app = RuntimeEnvironment.getApplication()
        val intent =
            Intent(app, NotificationOpenedActivity::class.java).apply {
                putExtra("notification", data)
                if (unsubscribeUrl != null) {
                    putExtra(NotificationOpenedActivity.EXTRA_UNSUBSCRIBE_URL, unsubscribeUrl.toString())
                }
            }
        val controller = Robolectric.buildActivity(NotificationOpenedActivity::class.java, intent)
        controller.get().setTheme(R.style.Theme_AppCompat)
        return controller.create().get()
    }

    private fun verifyClickTracked(activity: NotificationOpenedActivity) {
        verify(exactly = 1) {
            NotiflyLogUtil.logEventNonBlocking(
                activity,
                "push_click",
                match { it["campaign_id"] == "campaign" && it["notifly_message_id"] == "message" },
                any(),
                true,
            )
        }
        verify(exactly = 1) { PushNotificationManager.notificationOpened(any()) }
    }
}
