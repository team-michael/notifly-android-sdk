package tech.notifly.utils

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import tech.notifly.Notifly
import tech.notifly.application.ApplicationService
import tech.notifly.application.IApplicationService
import tech.notifly.http.HttpResponse
import tech.notifly.http.IHttpClient
import tech.notifly.inapp.InAppMessageManager
import tech.notifly.inapp.InAppMessageScheduler
import tech.notifly.inapp.models.Campaign
import tech.notifly.inapp.models.EventIntermediateCounts
import tech.notifly.inapp.models.UserData
import tech.notifly.inapp.popupCampaign
import tech.notifly.inapp.popupCampaignWire
import tech.notifly.kmp.popup.PopupFactory
import tech.notifly.kmp.popup.PopupRenderer
import tech.notifly.sdk.ISdkLifecycleListener
import tech.notifly.sdk.NotiflySdkState
import tech.notifly.sdk.NotiflySdkStateManager
import tech.notifly.services.NotiflyServiceProvider
import tech.notifly.storage.NotiflyStorage
import tech.notifly.storage.NotiflyStorageItem
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NotiflyLogUtilTest {
    private lateinit var context: Context
    private lateinit var applicationService: IApplicationService
    private lateinit var httpClient: IHttpClient
    private lateinit var requestBodies: MutableList<JSONObject>
    private lateinit var requestBodySnapshots: MutableList<String>

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        httpClient = mockk()
        requestBodies = mutableListOf()
        requestBodySnapshots = mutableListOf()

        mockkObject(NotiflyStorage)
        every {
            NotiflyStorage.get(context, NotiflyStorageItem.COGNITO_ID_TOKEN)
        } returns COGNITO_ID_TOKEN
        every {
            NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID)
        } returns EXTERNAL_USER_ID
        every {
            NotiflyStorage.get(context, NotiflyStorageItem.PROJECT_ID)
        } returns PROJECT_ID

        mockkObject(NotiflyAuthUtil)
        coEvery { NotiflyAuthUtil.getNotiflyUserId(context) } returns NOTIFLY_USER_ID

        mockkObject(NotiflyDeviceUtil)
        coEvery { NotiflyDeviceUtil.getExternalDeviceId(context) } returns EXTERNAL_DEVICE_ID
        coEvery { NotiflyDeviceUtil.getOsVersion() } returns OS_VERSION
        coEvery { NotiflyDeviceUtil.getAppVersion(context) } returns APP_VERSION
        every { NotiflyDeviceUtil.getPlatform() } returns PLATFORM

        mockkObject(NotiflyFirebaseUtil)
        coEvery { NotiflyFirebaseUtil.getFcmToken() } returns FCM_TOKEN

        mockkObject(NotiflyTimerUtil)
        every { NotiflyTimerUtil.getTimestampMillis() } returns TIMESTAMP_MILLIS
        every { NotiflyTimerUtil.getTimestampMicros() } returns TIMESTAMP_MICROS

        applicationService = mockk()
        every { applicationService.current } returns null

        mockkObject(NotiflyServiceProvider)
        every {
            NotiflyServiceProvider.getService<IApplicationService>()
        } returns applicationService
        every {
            NotiflyServiceProvider.getService<IHttpClient>()
        } returns httpClient
    }

    @After
    fun tearDown() {
        Notifly.setEventLoggingEnabled(true)
        InAppMessageScheduler.descheduleAll()
        unmockkAll()
    }

    @Test
    fun `disabling before initialization survives initialization and a user change`() =
        runTest {
            captureSuccessfulRequests()
            val initialized = Notifly::class.java.getDeclaredField("isInitialized").apply { isAccessible = true }
            val wasInitialized = initialized.getBoolean(null)
            val previousState = NotiflySdkStateManager.getState()
            val listener = mockk<ISdkLifecycleListener>(relaxed = true)
            NotiflySdkStateManager.addSdkLifecycleListener(listener)
            try {
                isolateInitialization()
                initialized.setBoolean(null, false)
                NotiflySdkStateManager.setState(NotiflySdkState.NOT_INITIALIZED)
                NotiflyLogUtil.logEvent(context, "default")
                Notifly.setEventLoggingEnabled(false)
                Notifly.initialize(context, PROJECT_ID, "test-user")
                assertEquals(NotiflySdkState.READY, NotiflySdkStateManager.getState())
                NotiflyLogUtil.logEvent(context, "after_init")

                Notifly.setUserId(context, "another-user")
                verify(timeout = 5000) { listener.onStateChanged(NotiflySdkState.REFRESHING, NotiflySdkState.READY) }
                NotiflyLogUtil.logEvent(context, "after_user_change")
                assertEquals(listOf("default", "set_user_properties"), uploadedNames())
            } finally {
                NotiflySdkStateManager.removeSdkLifecycleListener(listener)
                NotiflySdkStateManager.setState(previousState)
                initialized.setBoolean(null, wasInitialized)
            }
        }

    private fun isolateInitialization() {
        mockkConstructor(ApplicationService::class)
        every { anyConstructed<ApplicationService>().start(context) } returns Unit
        every { NotiflyServiceProvider.register(IApplicationService::class.java, any()) } returns Unit
        every { NotiflyServiceProvider.register(IHttpClient::class.java, any()) } returns Unit
        every { NotiflyStorage.put(context, any<NotiflyStorageItem<String?>>(), any()) } returns Unit
        every { NotiflyStorage.get(context, NotiflyStorageItem.USERNAME) } returns "test-user"
        every { NotiflyStorage.get(context, NotiflyStorageItem.PASSWORD) } returns "test-user"
        mockkObject(NotiflySdkStateManager, InAppMessageManager)
        every { NotiflySdkStateManager.addSdkLifecycleListener(any()) } returns Unit
        coEvery { InAppMessageManager.refresh(context, any()) } returns Unit
    }

    @Test
    fun `disabled custom event still reaches in app evaluation`() =
        runTest {
            val campaign =
                Campaign.fromJSONObject(
                    popupCampaignWire()
                        .put("delay", 5)
                        .put("triggering_conditions", JSONArray("""[[{"type":"event_name","operator":"=","operand":"content_viewed"}]]"""))
                        .put("triggering_event_filters", JSONArray("""[[{"key":"category","operator":"=","value_type":"TEXT","value":"english"}]]"""))
                        .put("cancellation_conditions", JSONArray("""[[{"type":"event_name","operator":"=","operand":"cancel"}]]""")),
                )
            val counts = initializeCampaign(campaign)
            Notifly.setEventLoggingEnabled(false)
            val keys = listOf("category")
            NotiflyLogUtil.logEvent(context, "content_viewed", mapOf("category" to "math"), keys)
            assertTrue(InAppMessageScheduler.getScheduledCampaignIds().isEmpty())
            NotiflyLogUtil.logEvent(context, "content_viewed", mapOf("category" to "english"), keys)
            assertEquals(listOf(campaign.id), InAppMessageScheduler.getScheduledCampaignIds())
            NotiflyLogUtil.logEvent(context, "cancel")
            assertTrue(InAppMessageScheduler.getScheduledCampaignIds().isEmpty())
            ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
            assertEquals(
                listOf(Triple("content_viewed", "math", 1), Triple("content_viewed", "english", 1), Triple("cancel", null, 1)),
                counts.map { Triple(it.name, it.eventParams["category"], it.count) },
            )
            coVerify(exactly = 0) { httpClient.post(any(), any(), any()) }
        }

    @Test
    fun `disabled custom event can still provide parameters to a server rendered popup`() =
        runTest {
            val renderer = mockk<PopupRenderer>()
            mockkObject(PopupFactory)
            every { PopupFactory.create(any()) } returns renderer
            every { renderer.render(any(), any()) } returns mockk(relaxed = true)
            initializeCampaign(popupCampaign("ssr"))
            val params = mapOf("amount" to 100)
            Notifly.setEventLoggingEnabled(false)
            NotiflyLogUtil.logEvent(context, "purchase", params)
            ShadowLooper.idleMainLooper()

            verify(exactly = 1) { renderer.render(match { it.eventName == "purchase" && it.eventParams == params }, any()) }
            coVerify(exactly = 0) { httpClient.post(any(), any(), any()) }
        }

    @Test
    fun `disabled custom events do not affect internal events or their payloads`() =
        runTest {
            captureSuccessfulRequests()
            Notifly.setEventLoggingEnabled(false)
            NotiflyLogUtil.logEvent(context, "content_viewed", mapOf("category" to "english"))
            NotiflyUserUtil.sessionStart(context)
            NotiflyUserUtil.setUserProperties(context, mapOf("member" to true))
            for (name in listOf("in_app_message_show", "main_button_click", "push_click")) {
                NotiflyLogUtil.logEvent(context, name, mapOf("campaign_id" to "campaign-a"), isInternalEvent = true)
            }
            NotiflyLogUtil.logEvent(context, "session_start")

            assertEquals(listOf("session_start", "set_user_properties", "in_app_message_show", "main_button_click", "push_click"), uploadedNames())
            requestBodies.map(::eventData).forEach {
                assertTrue(it.getBoolean("is_internal_event"))
                assertFalse(it.toString().contains("content_viewed"))
                assertFalse(it.toString().contains("english"))
            }
        }

    @Test
    fun `disabled event without an activity skips evaluation and retries while accepted events keep retrying`() =
        runTest {
            mockkObject(InAppMessageManager)
            coEvery { httpClient.post(any(), any(), any()) } answers {
                captureRequestBody(secondArg())
                if (requestBodies.size == 1) {
                    Notifly.setEventLoggingEnabled(false)
                    HttpResponse(statusCode = 500, payload = null)
                } else {
                    HttpResponse(statusCode = 200, payload = "{}")
                }
            }
            Notifly.setEventLoggingEnabled(false)
            NotiflyLogUtil.logEvent(context, "blocked")
            verify(exactly = 0) {
                InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(any(), any(), any(), any(), any(), any())
                NotiflyStorage.get(context, NotiflyStorageItem.COGNITO_ID_TOKEN)
            }
            coVerify(exactly = 0) {
                NotiflyAuthUtil.getNotiflyUserId(context)
                NotiflyFirebaseUtil.getFcmToken()
                httpClient.post(any(), any(), any())
            }

            Notifly.setEventLoggingEnabled(true)
            NotiflyLogUtil.logEvent(context, "accepted")
            NotiflyLogUtil.logEvent(context, "blocked_again")
            Notifly.setEventLoggingEnabled(true)
            NotiflyLogUtil.logEvent(context, "next")
            assertEquals(listOf("accepted", "accepted", "next"), uploadedNames())
        }

    private suspend fun initializeCampaign(campaign: Campaign): List<EventIntermediateCounts> {
        captureSuccessfulRequests()
        every { applicationService.current } returns mockk()
        every { applicationService.isInForeground } returns true
        val counts = mutableListOf<EventIntermediateCounts>()
        val state = NotiflySyncStateUtil.FetchStateOutput(mutableListOf(campaign), counts, UserData.getSkeleton(context))
        mockkObject(NotiflySyncStateUtil)
        coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
        InAppMessageManager.initialize(context)
        return counts
    }

    private fun captureSuccessfulRequests() {
        coEvery { httpClient.post(any(), any(), any()) } answers {
            captureRequestBody(secondArg())
            HttpResponse(statusCode = 200, payload = "{}")
        }
    }

    private fun uploadedNames() = requestBodies.map { eventData(it).getString("name") }

    @Test
    fun `retry reuses the original request payload`() =
        runTest {
            coEvery { httpClient.post(any(), any(), any()) } answers {
                captureRequestBody(secondArg())
                if (requestBodies.size == 1) {
                    HttpResponse(statusCode = 500, payload = null)
                } else {
                    HttpResponse(statusCode = 200, payload = "{}")
                }
            }

            NotiflyLogUtil.logEvent(
                context = context,
                eventName = EVENT_NAME,
                eventParams = mapOf("amount" to 100),
            )

            assertEquals(2, requestBodies.size)
            assertSame(requestBodies[0], requestBodies[1])
            assertEquals(requestBodySnapshots[0], requestBodySnapshots[1])

            val firstData = eventData(requestBodies[0])
            val retryData = eventData(requestBodies[1])
            assertEquals(firstData.getString("id"), retryData.getString("id"))
            assertEquals(firstData.getLong("time"), retryData.getLong("time"))
        }

    @Test
    fun `retry uses the latest authorization token`() =
        runTest {
            every {
                NotiflyStorage.get(context, NotiflyStorageItem.COGNITO_ID_TOKEN)
            } returnsMany listOf(COGNITO_ID_TOKEN, REFRESHED_COGNITO_ID_TOKEN)
            val authorizationTokens = mutableListOf<String?>()
            coEvery { httpClient.post(any(), any(), any()) } answers {
                captureRequestBody(secondArg())
                authorizationTokens += thirdArg<Map<String, String>?>()?.get("Authorization")
                if (requestBodies.size == 1) {
                    HttpResponse(statusCode = 500, payload = null)
                } else {
                    HttpResponse(statusCode = 200, payload = "{}")
                }
            }

            NotiflyLogUtil.logEvent(context, EVENT_NAME)

            assertEquals(
                listOf(COGNITO_ID_TOKEN, REFRESHED_COGNITO_ID_TOKEN),
                authorizationTokens,
            )
        }

    @Test
    fun `separate events get different IDs at the same timestamp`() =
        runTest {
            coEvery { httpClient.post(any(), any(), any()) } answers {
                captureRequestBody(secondArg())
                HttpResponse(statusCode = 200, payload = "{}")
            }

            NotiflyLogUtil.logEvent(context, EVENT_NAME)
            NotiflyLogUtil.logEvent(context, EVENT_NAME)

            assertEquals(2, requestBodies.size)
            val firstData = eventData(requestBodies[0])
            val secondData = eventData(requestBodies[1])

            assertEquals(firstData.getLong("time"), secondData.getLong("time"))
            assertNotEquals(firstData.getString("id"), secondData.getString("id"))
        }

    @Test
    fun `retry stops after three attempts and keeps the original payload`() =
        runTest {
            coEvery { httpClient.post(any(), any(), any()) } answers {
                captureRequestBody(secondArg())
                HttpResponse(statusCode = 500, payload = null)
            }

            NotiflyLogUtil.logEvent(context, EVENT_NAME)

            assertEquals(4, requestBodies.size)
            requestBodies.drop(1).forEach { retryBody ->
                assertSame(requestBodies.first(), retryBody)
            }
            requestBodySnapshots.drop(1).forEach { retrySnapshot ->
                assertEquals(requestBodySnapshots.first(), retrySnapshot)
            }
        }

    private fun captureRequestBody(body: JSONObject) {
        requestBodies += body
        requestBodySnapshots += body.toString()
    }

    private fun eventData(body: JSONObject): JSONObject =
        JSONObject(
            body
                .getJSONArray("records")
                .getJSONObject(0)
                .getString("data"),
        )

    companion object {
        private const val COGNITO_ID_TOKEN = "cognito-token"
        private const val REFRESHED_COGNITO_ID_TOKEN = "refreshed-cognito-token"
        private const val EXTERNAL_USER_ID = "external-user-id"
        private const val PROJECT_ID = "0123456789abcdef0123456789abcdef"
        private const val NOTIFLY_USER_ID = "abcdef0123456789abcdef0123456789"
        private const val EXTERNAL_DEVICE_ID = "external-device-id"
        private const val OS_VERSION = "14"
        private const val APP_VERSION = "1.0.0"
        private const val PLATFORM = "android"
        private const val FCM_TOKEN = "fcm-token"
        private const val TIMESTAMP_MILLIS = 1_725_438_000_000L
        private const val TIMESTAMP_MICROS = 1_725_438_000_000_000L
        private const val EVENT_NAME = "purchase"
    }
}
