package tech.notifly.inapp

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.provider.Settings
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import tech.notifly.application.IApplicationService
import tech.notifly.http.HttpResponse
import tech.notifly.http.IHttpClient
import tech.notifly.inapp.models.Campaign
import tech.notifly.inapp.models.EventIntermediateCounts
import tech.notifly.inapp.models.UserData
import tech.notifly.inapp.models.ValueType
import tech.notifly.sdk.NotiflySdkState
import tech.notifly.sdk.NotiflySdkStateManager
import tech.notifly.services.NotiflyServiceProvider
import tech.notifly.storage.NotiflyStorage
import tech.notifly.storage.NotiflyStorageItem
import tech.notifly.utils.NotiflySyncStateUtil
import tech.notifly.utils.NotiflyTimerUtil
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowSettings::class])
class InAppMessageManagerTest {
    private lateinit var context: Context

    @Before
    fun setup() {
        context = mockk<Context>()
        setupPackageInfo()
        setupSharedPreferences()
        setupAndroidId()
        setupNotiflyStorage()
        setupHttpClient()
        setupNotiflyServiceProvider()
    }

    private fun setupPackageInfo() {
        val packageManager = mockk<PackageManager>()
        val packageInfo = mockk<PackageInfo>()
        packageInfo.versionName = "1.0.0"
        every { context.packageManager } returns packageManager
        every { context.packageName } returns "com.example.app"
        every { packageManager.getPackageInfo("com.example.app", 0) } returns packageInfo
    }

    private fun setupSharedPreferences() {
        val sharedPreferences = mockk<SharedPreferences>()
        val editor = mockk<SharedPreferences.Editor>()
        every { context.getSharedPreferences("NotiflyAndroidSDKPlainStorage", 0) } returns sharedPreferences
        every { sharedPreferences.getString(any(), any()) } returns null
        every { sharedPreferences.edit() } returns editor
        setupSharedPreferencesEditor(editor)
    }

    private fun setupSharedPreferencesEditor(editor: SharedPreferences.Editor) {
        every { editor.putString(any(), any()) } returns editor
        every { editor.putInt(any(), any()) } returns editor
        every { editor.putLong(any(), any()) } returns editor
        every { editor.putFloat(any(), any()) } returns editor
        every { editor.putBoolean(any(), any()) } returns editor
        every { editor.remove(any()) } returns editor
        every { editor.clear() } returns editor
        every { editor.apply() } just Runs
    }

    private fun setupAndroidId() {
        val contentResolver = RuntimeEnvironment.application.contentResolver
        every { context.contentResolver } returns contentResolver
        Settings.Secure.putString(contentResolver, Settings.Secure.ANDROID_ID, "test_android_id")
    }

    private fun setupNotiflyStorage() {
        mockkObject(NotiflyStorage)
        every { NotiflyStorage.get(context, NotiflyStorageItem.USERNAME) } returns "testUsername"
        every { NotiflyStorage.get(context, NotiflyStorageItem.PASSWORD) } returns "testPassword"
        every { NotiflyStorage.get(context, NotiflyStorageItem.PROJECT_ID) } returns "testProjectId"
    }

    private fun setupHttpClient() {
        val httpClient = mockk<IHttpClient>()
        setupHttpResponses(httpClient)
        mockkObject(NotiflyServiceProvider)
        every { NotiflyServiceProvider.getService<IHttpClient>() } returns httpClient
    }

    private fun setupHttpResponses(httpClient: IHttpClient) {
        val httpResponse =
            HttpResponse(
                statusCode = 200,
                payload = """{"data":"testCognitoIdToken"}""",
                throwable = null,
            )
        coEvery { httpClient.post(any(), any(), any()) } returns httpResponse

        val campaign = createDummyCampaign()
        val getUserStateResponse = createGetUserStateResponse(campaign)
        coEvery {
            httpClient.get(
                url = match { it.startsWith("https://api.notifly.tech/user-state/") },
                headers = any(),
            )
        } returns getUserStateResponse
    }

    private fun createDummyCampaign(
        id: String = "test_campaign_id",
        start: Long = 0,
        segmentInfo: JSONObject = JSONObject().put("groups", JSONArray()),
        delay: Int = 0,
    ): Campaign =
        Campaign.fromJSONObject(
            popupCampaignWire()
                .put("id", id)
                .put("starts", JSONArray().put(start))
                .put("segment_info", segmentInfo)
                .put("delay", delay)
                .put("triggering_conditions", JSONArray("""[[{"type":"event_name","operator":"=","operand":"test_event"}]]""")),
        )

    private fun createEventCountSegmentInfo(
        expectedCount: Int,
        eventName: String = "test_event",
        days: Int? = null,
    ): JSONObject =
        JSONObject().put(
            "groups",
            JSONArray().put(
                JSONObject().put(
                    "conditions",
                    JSONArray().put(
                        JSONObject()
                            .put("unit", "event")
                            .put("operator", "=")
                            .put("value", expectedCount)
                            .put("event", eventName)
                            .put("event_condition_type", if (days == null) "count X" else "count X in Y days")
                            .put("secondary_value", days),
                    ),
                ),
            ),
        )

    private suspend fun operationCompletesWhileEventIsProcessing(operation: suspend () -> Unit): Boolean {
        val campaign =
            createDummyCampaign(
                start = 0,
                segmentInfo = createEventCountSegmentInfo(expectedCount = 1),
            )
        val state =
            NotiflySyncStateUtil.FetchStateOutput(
                campaigns = mutableListOf(campaign),
                eventCounts = mutableListOf(),
                userData = UserData.getSkeleton(context),
            )
        val eventEnteredSchedule = CountDownLatch(1)
        val releaseEvent = CountDownLatch(1)
        val operationStarted = CountDownLatch(1)
        val operationCompleted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        mockkObject(NotiflySyncStateUtil)
        mockkObject(InAppMessageScheduler)
        return try {
            coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
            every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
            every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } answers {
                eventEnteredSchedule.countDown()
                releaseEvent.await(5, TimeUnit.SECONDS)
                Unit
            }

            InAppMessageManager.initialize(context)
            val eventCall =
                executor.submit {
                    InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                        context = context,
                        eventName = "test_event",
                        externalUserId = null,
                        eventParams = emptyMap(),
                        isInternalEvent = false,
                    )
                }
            assertTrue(eventEnteredSchedule.await(5, TimeUnit.SECONDS))

            val operationCall =
                executor.submit {
                    runBlocking {
                        operationStarted.countDown()
                        operation()
                        operationCompleted.countDown()
                    }
                }
            assertTrue(operationStarted.await(5, TimeUnit.SECONDS))
            val completedDuringEvent = operationCompleted.await(500, TimeUnit.MILLISECONDS)

            releaseEvent.countDown()
            eventCall.get(5, TimeUnit.SECONDS)
            operationCall.get(5, TimeUnit.SECONDS)
            completedDuringEvent
        } finally {
            releaseEvent.countDown()
            executor.shutdownNow()
            unmockkObject(InAppMessageScheduler)
            unmockkObject(NotiflySyncStateUtil)
        }
    }

    private fun setupNotiflyServiceProvider() {
        val applicationService = mockk<IApplicationService>()
        every { applicationService.isInForeground } returns true
        every { NotiflyServiceProvider.getService<IApplicationService>() } returns applicationService
    }

    private fun createGetUserStateResponse(campaign: Campaign): HttpResponse =
        HttpResponse(
            statusCode = 200,
            payload =
                JSONObject()
                    .put("campaignData", JSONArray().put(popupCampaignWire().put("id", campaign.id)))
                    .put("eventIntermediateCountsData", JSONArray())
                    .put("userData", JSONObject())
                    .toString(),
            throwable = null,
        )

    @Test
    fun `is null matches an absent user property without a value type`() =
        runTest {
            assertWireCampaignSchedules(
                segmentInfo = """{"groups":[{"conditions":[{"unit":"user","attribute":"membership","operator":"IS_NULL"}]}]}""",
            )
        }

    @Test
    fun `is null rejects a present user property`() =
        runTest {
            assertWireCampaignSchedules(
                segmentInfo = """{"groups":[{"conditions":[{"unit":"user","attribute":"membership","operator":"IS_NULL"}]}]}""",
                userProperties = mapOf("membership" to "gold"),
                expected = false,
            )
        }

    @Test
    fun `is null rejects a condition without an attribute`() =
        runTest {
            assertWireCampaignSchedules(
                segmentInfo = """{"groups":[{"conditions":[{"unit":"user","operator":"IS_NULL"}]}]}""",
                expected = false,
            )
        }

    @Test
    fun `is not null matches any present scalar user property without a value type`() =
        runTest {
            assertWireCampaignSchedules(
                segmentInfo =
                    """
                    {"groups":[{"conditions":[
                      {"unit":"user","attribute":"membership","operator":"IS_NOT_NULL"},
                      {"unit":"user","attribute":"purchase_count","operator":"IS_NOT_NULL"},
                      {"unit":"user","attribute":"subscribed","operator":"IS_NOT_NULL"}
                    ]}]}
                    """.trimIndent(),
                userProperties = mapOf("membership" to "gold", "purchase_count" to 0, "subscribed" to false),
            )
        }

    @Test
    fun `valid segment group still matches after malformed group`() =
        runTest {
            assertWireCampaignSchedules(
                segmentInfo =
                    """
                    {"groups": [false, {"conditions": [{"unit": "user", "attribute": "tier", "operator": "=", "valueType": "TEXT", "value": "gold"}]}]}
                    """.trimIndent(),
                userProperties = mapOf("tier" to "gold"),
            )
        }

    @Test
    fun `segment and trigger accept json arrays in user properties and event parameters`() =
        runTest {
            assertWireCampaignSchedules(
                segmentInfo =
                    """
                    {"groups":[{"conditions":[{
                      "unit":"user","attribute":"tiers","operator":"CONTAINS_ANY_OF","valueType":"TEXT",
                      "comparison_parameter":"allowed","useEventParamsAsConditionValue":true
                    }]}]}
                    """.trimIndent(),
                triggeringEventFilters = """[[{"key":"tags","operator":"@>","value_type":"TEXT","value":"paid"}]]""",
                userProperties = mapOf("tiers" to JSONArray().put(JSONObject.NULL).put("gold")),
                eventParams = mapOf("allowed" to "old", "tags" to JSONArray().put(JSONObject.NULL).put("paid")),
            )
        }

    @Test
    fun `trigger applies partial regex and matches explicit json null filter`() =
        runTest {
            assertWireCampaignSchedules(
                segmentInfo = """{"groups": []}""",
                triggeringConditions = """[[{"type":"event_name","operator":"matches_regex","operand":"chas"}]]""",
                triggeringEventFilters = """[[{"key":"coupon","operator":"IS_NULL"}]]""",
                eventParams = mapOf("coupon" to JSONObject.NULL),
            )
        }

    @Test
    fun `device version and active user metadata are evaluated together`() =
        runTest {
            every { NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID) } returns "member-1"
            assertWireCampaignSchedules(
                segmentInfo =
                    """
                    {"groups":[{"conditions":[
                      {"unit":"device","attribute":"app_version","operator":">","valueType":"TEXT","value":"1.0.0-beta"},
                      {"unit":"user_metadata","attribute":"external_user_id","operator":"=","valueType":"TEXT","value":"member-1"}
                    ]}]}
                    """.trimIndent(),
                externalUserId = "member-1",
            )
        }

    @Test
    fun `external user ID targeting uses the current account after a switch`() =
        runTest {
            every { NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID) } returns "user-b"

            fun segmentFor(userId: String) =
                """
                {"groups":[{"conditions":[{
                  "unit":"user_metadata","attribute":"external_user_id","operator":"=","valueType":"TEXT","value":"$userId"
                }]}]}
                """.trimIndent()

            assertWireCampaignSchedules(
                segmentInfo = segmentFor("user-a"),
                externalUserId = "user-a",
                expected = false,
            )
            assertWireCampaignSchedules(
                segmentInfo = segmentFor("user-b"),
                externalUserId = "user-a",
            )
        }

    @Test
    fun `testing campaign checks the current account after a switch`() =
        runTest {
            every { NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID) } returns "user-b"
            val segmentInfo =
                """
                {"groups":[{"conditions":[{
                  "unit":"user_metadata","attribute":"external_user_id","operator":"=","valueType":"TEXT","value":"user-b"
                }]}]}
                """.trimIndent()
            val wire = popupCampaignWire().put("testing", true)

            assertWireCampaignSchedules(
                segmentInfo = segmentInfo,
                externalUserId = "user-a",
                expected = false,
                wire = wire.put("whitelist", JSONArray().put("user-a")),
            )
            assertWireCampaignSchedules(
                segmentInfo = segmentInfo,
                externalUserId = "user-a",
                wire = wire.put("whitelist", JSONArray().put("user-b")),
            )
        }

    @Test
    fun `rolling count includes the current event once on the Seoul calendar date`() =
        runTest {
            mockkObject(NotiflyTimerUtil)
            try {
                every { NotiflyTimerUtil.getTimestampMillis() } returns 1_767_193_200_000L // 2026-01-01 00:00 KST
                assertWireCampaignSchedules(
                    segmentInfo =
                        """
                        {"groups":[{"conditions":[
                          {"unit":"event","event":"purchase","event_condition_type":"count X in Y days","secondary_value":0,"operator":"=","value":3},
                          {"unit":"event","event":"refund","event_condition_type":"count X","operator":"=","value":0}
                        ]}]}
                        """.trimIndent(),
                    eventCounts =
                        listOf(
                            EventIntermediateCounts("2025-12-31", "purchase", 9, emptyMap()),
                            EventIntermediateCounts("2026-01-01", "purchase", 2, emptyMap()),
                        ),
                )
            } finally {
                unmockkObject(NotiflyTimerUtil)
            }
        }

    @Test
    fun `campaign start is checked after the signed 32 bit epoch boundary`() =
        runTest {
            mockkObject(NotiflyTimerUtil)
            try {
                every { NotiflyTimerUtil.getTimestampMillis() } returns 2_147_483_648_000L
                assertWireCampaignSchedules(wire = popupCampaignWire().put("starts", JSONArray().put(2_147_483_648L)))
                assertWireCampaignSchedules(
                    wire = popupCampaignWire().put("starts", JSONArray().put(2_147_483_649L)),
                    expected = false,
                )
            } finally {
                unmockkObject(NotiflyTimerUtil)
            }
        }

    @Test
    fun `campaign end beyond the signed 32 bit epoch boundary is inclusive`() =
        runTest {
            mockkObject(NotiflyTimerUtil)
            try {
                val wire = popupCampaignWire().put("end", 2_147_483_650L)
                every { NotiflyTimerUtil.getTimestampMillis() } returns 2_147_483_650_999L
                assertWireCampaignSchedules(wire = wire)

                every { NotiflyTimerUtil.getTimestampMillis() } returns 2_147_483_651_000L
                assertWireCampaignSchedules(wire = wire, expected = false)
            } finally {
                unmockkObject(NotiflyTimerUtil)
            }
        }

    @Test
    fun `delayed display clears a saved campaign hide across the signed 32 bit epoch boundary`() =
        runTest {
            mockkObject(NotiflyTimerUtil)
            try {
                every { NotiflyTimerUtil.getTimestampMillis() } returns 2_147_483_646_000L
                val wire = popupCampaignWire()
                val hiddenUntil = mapOf(wire.getString("id") to Int.MAX_VALUE)
                assertWireCampaignSchedules(wire = wire, campaignHiddenUntil = hiddenUntil, expected = false)
                assertWireCampaignSchedules(wire = wire.put("delay", 2), campaignHiddenUntil = hiddenUntil)
            } finally {
                unmockkObject(NotiflyTimerUtil)
            }
        }

    @Test
    fun `delayed display clears a saved template hide across the signed 32 bit epoch boundary`() =
        runTest {
            mockkObject(NotiflyTimerUtil)
            try {
                every { NotiflyTimerUtil.getTimestampMillis() } returns 2_147_483_646_000L
                val wire = popupCampaignWire()
                val properties = mapOf("hide_in_app_message_until_test-template" to Int.MAX_VALUE)
                assertWireCampaignSchedules(wire = wire, userProperties = properties, expected = false)
                assertWireCampaignSchedules(wire = wire.put("delay", 2), userProperties = properties)
            } finally {
                unmockkObject(NotiflyTimerUtil)
            }
        }

    private suspend fun assertWireCampaignSchedules(
        segmentInfo: String = """{"groups": []}""",
        triggeringConditions: String? = null,
        triggeringEventFilters: String? = null,
        userProperties: Map<String, Any?> = emptyMap(),
        eventParams: Map<String, Any?> = emptyMap(),
        externalUserId: String? = null,
        eventCounts: List<EventIntermediateCounts> = emptyList(),
        expected: Boolean = true,
        wire: JSONObject = popupCampaignWire(),
        campaignHiddenUntil: Map<String, Int> = emptyMap(),
    ) {
        wire.put("segment_info", JSONObject(segmentInfo))
        if (triggeringConditions != null) wire.put("triggering_conditions", JSONArray(triggeringConditions))
        if (triggeringEventFilters != null) wire.put("triggering_event_filters", JSONArray(triggeringEventFilters))
        val campaign = Campaign.fromJSONObject(wire)
        val state =
            NotiflySyncStateUtil.FetchStateOutput(
                campaigns = mutableListOf(campaign),
                eventCounts = eventCounts.toMutableList(),
                userData =
                    UserData.getSkeleton(context).copy(
                        userProperties = userProperties.toMutableMap(),
                        campaignHiddenUntil = campaignHiddenUntil.toMutableMap(),
                    ),
            )
        mockkObject(NotiflySyncStateUtil)
        mockkObject(InAppMessageScheduler)
        try {
            coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
            every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
            every { InAppMessageScheduler.schedule(context, campaign, "purchase", eventParams) } just runs
            InAppMessageManager.initialize(context)

            InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(context, "purchase", externalUserId, eventParams, false)

            verify(exactly = if (expected) 1 else 0) { InAppMessageScheduler.schedule(context, campaign, "purchase", eventParams) }
        } finally {
            unmockkObject(InAppMessageScheduler)
            unmockkObject(NotiflySyncStateUtil)
        }
    }

    @Test
    fun `current event is included in in-app segment evaluation`() =
        runTest {
            val campaign =
                createDummyCampaign(
                    start = 0,
                    segmentInfo = createEventCountSegmentInfo(expectedCount = 1),
                )
            val unrelatedEventCampaign =
                createDummyCampaign(
                    id = "unrelated_event_campaign",
                    start = 0,
                    segmentInfo =
                        createEventCountSegmentInfo(
                            expectedCount = 1,
                            eventName = "unrelated_event",
                        ),
                    delay = 1,
                )
            val state =
                NotiflySyncStateUtil.FetchStateOutput(
                    campaigns = mutableListOf(campaign, unrelatedEventCampaign),
                    eventCounts = mutableListOf(),
                    userData = UserData.getSkeleton(context),
                )

            mockkObject(NotiflySyncStateUtil)
            mockkObject(InAppMessageScheduler)
            try {
                coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
                every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
                every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } just runs
                every { InAppMessageScheduler.schedule(context, unrelatedEventCampaign, any(), any()) } just runs

                InAppMessageManager.initialize(context)
                InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                    context = context,
                    eventName = "test_event",
                    externalUserId = null,
                    eventParams = emptyMap(),
                    isInternalEvent = false,
                )

                verify(exactly = 1) { InAppMessageScheduler.schedule(context, campaign, "test_event", emptyMap()) }
                verify(exactly = 0) { InAppMessageScheduler.schedule(context, unrelatedEventCampaign, any(), any()) }
            } finally {
                unmockkObject(InAppMessageScheduler)
                unmockkObject(NotiflySyncStateUtil)
            }
        }

    @Test
    fun `event count advances exactly once per local event`() =
        runTest {
            val campaign =
                createDummyCampaign(
                    start = 0,
                    segmentInfo = createEventCountSegmentInfo(expectedCount = 2),
                )
            val state =
                NotiflySyncStateUtil.FetchStateOutput(
                    campaigns = mutableListOf(campaign),
                    eventCounts = mutableListOf(),
                    userData = UserData.getSkeleton(context),
                )

            mockkObject(NotiflySyncStateUtil)
            mockkObject(InAppMessageScheduler)
            try {
                coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
                every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
                every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } just runs

                InAppMessageManager.initialize(context)
                InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                    context = context,
                    eventName = "test_event",
                    externalUserId = null,
                    eventParams = emptyMap(),
                    isInternalEvent = false,
                )
                verify(exactly = 0) { InAppMessageScheduler.schedule(context, campaign, any(), any()) }

                InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                    context = context,
                    eventName = "test_event",
                    externalUserId = null,
                    eventParams = emptyMap(),
                    isInternalEvent = false,
                )
                verify(exactly = 1) { InAppMessageScheduler.schedule(context, campaign, any(), any()) }
            } finally {
                unmockkObject(InAppMessageScheduler)
                unmockkObject(NotiflySyncStateUtil)
            }
        }

    @Test
    fun `concurrent events schedule exact count campaign once`() =
        runTest {
            val campaign =
                createDummyCampaign(
                    start = 0,
                    segmentInfo = createEventCountSegmentInfo(expectedCount = 1),
                )
            val state =
                NotiflySyncStateUtil.FetchStateOutput(
                    campaigns = mutableListOf(campaign),
                    eventCounts = mutableListOf(),
                    userData = UserData.getSkeleton(context),
                )
            val concurrentSchedules = CountDownLatch(2)
            val executor = Executors.newFixedThreadPool(2)

            mockkObject(NotiflySyncStateUtil)
            mockkObject(InAppMessageScheduler)
            try {
                coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
                every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
                every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } answers {
                    concurrentSchedules.countDown()
                    concurrentSchedules.await(1, TimeUnit.SECONDS)
                    Unit
                }

                InAppMessageManager.initialize(context)
                val calls =
                    List(2) {
                        executor.submit {
                            InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                                context = context,
                                eventName = "test_event",
                                externalUserId = null,
                                eventParams = emptyMap(),
                                isInternalEvent = false,
                            )
                        }
                    }
                calls.forEach { it.get(5, TimeUnit.SECONDS) }

                verify(exactly = 1) { InAppMessageScheduler.schedule(context, campaign, any(), any()) }
            } finally {
                executor.shutdownNow()
                unmockkObject(InAppMessageScheduler)
                unmockkObject(NotiflySyncStateUtil)
            }
        }

    private fun createRevalidationResponse(
        campaign: Campaign,
        membership: String,
        eventCount: Int,
        hiddenUntil: Int?,
    ): HttpResponse {
        val response = JSONObject(createGetUserStateResponse(campaign).payload!!)
        response.put(
            "userData",
            JSONObject()
                .put("user_properties", JSONObject().put("membership", membership))
                .put("campaign_hidden_until", JSONObject().apply { hiddenUntil?.let { put("hidden_campaign", it) } }),
        )
        response.put(
            "eventIntermediateCountsData",
            JSONArray("""[{"dt":"2026-10-22","name":"test_event","count":$eventCount,"event_params":{}}]"""),
        )
        return HttpResponse(statusCode = 200, payload = response.toString(), throwable = null)
    }

    private fun assertRevalidatedState(
        campaignId: String,
        membership: String?,
        eventCount: Int?,
        hiddenUntil: Int?,
    ) {
        val campaigns = InAppMessageManager::class.java.getDeclaredField("campaigns").apply { isAccessible = true }
        assertEquals(listOf(campaignId), (campaigns.get(InAppMessageManager) as List<*>).map { (it as Campaign).id })
        val counts = InAppMessageManager::class.java.getDeclaredField("eventCounts").apply { isAccessible = true }
        val expectedCounts = eventCount?.let { listOf(EventIntermediateCounts("2026-10-22", "test_event", it, emptyMap())) } ?: emptyList()
        assertEquals(expectedCounts, counts.get(InAppMessageManager))
        val userData = InAppMessageManager::class.java.getDeclaredField("userData").apply { isAccessible = true }
        val currentUserData = userData.get(InAppMessageManager) as UserData
        assertEquals(membership, currentUserData.userProperties["membership"])
        assertEquals(hiddenUntil?.let { mapOf("hidden_campaign" to it) } ?: emptyMap<String, Int>(), currentUserData.campaignHiddenUntil)
    }

    private fun createTagsIncludeSegmentInfo(tag: String): SegmentInfo =
        SegmentInfo(
            conditionGroup =
                listOf(
                    ConditionGroup(
                        conditions =
                            listOf(
                                Condition(
                                    unit = SegmentConditionUnitType.USER,
                                    operator = Operator.CONTAINS,
                                    value = tag,
                                    attribute = "tags",
                                    event = null,
                                    eventConditionType = null,
                                    secondaryValue = null,
                                    valueType = ValueType.TEXT,
                                    comparisonParameter = null,
                                    useEventParamsAsConditionValue = null,
                                ),
                            ),
                        conditionOperator = ConditionOperator.NULL,
                    ),
                ),
            groupOperator = GroupOperator.NULL,
        )

    private suspend fun scheduleCountWhenServerTagsInclude(tag: String): Int {
        val campaign = createDummyCampaign(start = 0, segmentInfo = createTagsIncludeSegmentInfo(tag))
        val httpClient = NotiflyServiceProvider.getService<IHttpClient>()
        every { Campaign.fromJSONObject(any()) } returns campaign
        coEvery { httpClient.get(any(), any()) } returns
            HttpResponse(
                statusCode = 200,
                payload =
                    """
                    {
                        "campaignData": [{}],
                        "eventIntermediateCountsData": [],
                        "userData": {"user_properties": {"tags": ["vip", "beta"]}}
                    }
                    """.trimIndent(),
                throwable = null,
            )
        var scheduleCount = 0
        mockkObject(InAppMessageScheduler)
        try {
            every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
            every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } answers { scheduleCount++ }
            InAppMessageManager.initialize(context)
            InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                context = context,
                eventName = "test_event",
                externalUserId = null,
                eventParams = emptyMap(),
                isInternalEvent = false,
            )
        } finally {
            unmockkObject(InAppMessageScheduler)
        }
        return scheduleCount
    }

    @Test
    fun `includes condition targets a server-synced array user property containing the value`() =
        runTest {
            assertEquals(1, scheduleCountWhenServerTagsInclude("vip"))
        }

    @Test
    fun `includes condition skips a server-synced array user property missing the value`() =
        runTest {
            assertEquals(0, scheduleCountWhenServerTagsInclude("gold"))
        }

    @Test
    fun `foreground revalidation only adds missing properties after the interval`() =
        runTest {
            val initialCampaign = createDummyCampaign(id = "initial_campaign")
            val updatedCampaign = createDummyCampaign(id = "updated_campaign")
            val httpClient = NotiflyServiceProvider.getService<IHttpClient>()
            var now = 1_000L
            mockkObject(NotiflyTimerUtil)
            try {
                every { NotiflyTimerUtil.getTimestampMillis() } answers { now }
                coEvery { httpClient.get(any(), any()) } returns createRevalidationResponse(initialCampaign, "silver", 2, 100)
                InAppMessageManager.initialize(context)
                InAppMessageManager.updateUserProperties(mapOf("membership" to "gold", "local_only" to true, "explicit_null" to null))

                val response = JSONObject(createRevalidationResponse(updatedCampaign, "stale", 99, 999).payload!!)
                response
                    .getJSONObject("userData")
                    .getJSONObject("user_properties")
                    .put("server_only", true)
                    .put("explicit_null", "must-not-restore")
                    .put("new_null", JSONObject.NULL)
                coEvery { httpClient.get(any(), any()) } returns HttpResponse(200, response.toString())
                now += 600_000L
                InAppMessageManager.maybeRevalidateCampaigns(context)
                assertRevalidatedState("initial_campaign", "gold", 2, 100)
                assertFalse(InAppMessageManager.hasSameUserProperties(mapOf("server_only" to true)))
                coVerify(exactly = 1) { httpClient.get(any(), any()) }

                now++
                InAppMessageManager.maybeRevalidateCampaigns(context)
                assertRevalidatedState("updated_campaign", "gold", 2, 100)
                assertTrue(
                    InAppMessageManager.hasSameUserProperties(
                        mapOf("local_only" to true, "explicit_null" to null, "server_only" to true, "new_null" to null),
                    ),
                )
                response.getJSONObject("userData").getJSONObject("user_properties").put("server_only", false)
                coEvery { httpClient.get(any(), any()) } returns HttpResponse(200, response.toString())
                now += 600_001L
                InAppMessageManager.maybeRevalidateCampaigns(context)
                assertTrue(InAppMessageManager.hasSameUserProperties(mapOf("server_only" to true)))
                assertRevalidatedState("updated_campaign", "gold", 2, 100)
                coVerify(exactly = 3) { httpClient.get(match { !it.contains("scope=") }, any()) }
            } finally {
                unmockkObject(NotiflyTimerUtil)
            }
        }

    @Test
    fun `foreground revalidation applies campaigns and preserves properties added while fetching`() =
        runTest {
            withPendingRevalidation(
                beforeResponse = {
                    InAppMessageManager.updateUserProperties(mapOf("membership" to "local", "created_during_fetch" to "local"))
                },
                assertState = {
                    assertRevalidatedState("stale_campaign", "local", 2, 100)
                    assertTrue(InAppMessageManager.hasSameUserProperties(mapOf("created_during_fetch" to "local")))
                },
            )
        }

    @Test
    fun `user property logging completes when foreground refresh adds a key`() =
        runTest {
            val campaign = createDummyCampaign()
            val httpClient = NotiflyServiceProvider.getService<IHttpClient>()
            coEvery { httpClient.get(any(), any()) } returns createRevalidationResponse(campaign, "silver", 2, 100)
            InAppMessageManager.initialize(context)
            val enteredLog = CountDownLatch(1)
            val releaseLog = CountDownLatch(1)
            val requestStarted = CountDownLatch(1)
            val refreshCompleted = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            val localValue =
                object {
                    override fun toString(): String {
                        enteredLog.countDown()
                        check(releaseLog.await(5, TimeUnit.SECONDS))
                        return "local"
                    }
                }
            mockkObject(NotiflyTimerUtil)
            try {
                every { NotiflyTimerUtil.getTimestampMillis() } returns Long.MAX_VALUE
                val response = JSONObject(createRevalidationResponse(campaign, "stale", 99, 999).payload!!)
                response.getJSONObject("userData").getJSONObject("user_properties").put("server_only", true)
                coEvery { httpClient.get(any(), any()) } answers {
                    requestStarted.countDown()
                    HttpResponse(200, response.toString())
                }
                val update =
                    executor.submit {
                        InAppMessageManager.updateUserProperties(mapOf("membership" to localValue, "following_key" to true))
                    }
                assertTrue(enteredLog.await(5, TimeUnit.SECONDS))
                val refresh =
                    executor.submit {
                        runBlocking { InAppMessageManager.maybeRevalidateCampaigns(context) }
                        refreshCompleted.countDown()
                    }
                assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
                val completedDuringLog = refreshCompleted.await(500, TimeUnit.MILLISECONDS)
                releaseLog.countDown()
                update.get(5, TimeUnit.SECONDS)
                refresh.get(5, TimeUnit.SECONDS)
                assertFalse(completedDuringLog)
                assertTrue(InAppMessageManager.hasSameUserProperties(mapOf("membership" to localValue, "server_only" to true)))
            } finally {
                releaseLog.countDown()
                executor.shutdownNow()
                executor.awaitTermination(5, TimeUnit.SECONDS)
                unmockkObject(NotiflyTimerUtil)
            }
        }

    @Test
    fun `failed revalidation preserves cached state and the retry interval`() =
        runTest {
            val campaign = createDummyCampaign()
            val updatedCampaign = createDummyCampaign(id = "updated_campaign")
            val httpClient = NotiflyServiceProvider.getService<IHttpClient>()
            var now = 1_000L
            mockkObject(NotiflyTimerUtil)
            try {
                every { NotiflyTimerUtil.getTimestampMillis() } answers { now }
                coEvery { httpClient.get(any(), any()) } returns createRevalidationResponse(campaign, "silver", 2, 100)
                InAppMessageManager.initialize(context)

                coEvery { httpClient.get(any(), any()) } returns HttpResponse(statusCode = 500, payload = "", throwable = null)
                now += 600_001L
                InAppMessageManager.maybeRevalidateCampaigns(context)
                assertRevalidatedState(campaign.id, "silver", 2, 100)

                now += 600_000L
                InAppMessageManager.maybeRevalidateCampaigns(context)
                coVerify(exactly = 2) { httpClient.get(any(), any()) }

                coEvery { httpClient.get(any(), any()) } returns createRevalidationResponse(updatedCampaign, "gold", 5, 200)
                now++
                InAppMessageManager.maybeRevalidateCampaigns(context)
                assertRevalidatedState("updated_campaign", "silver", 2, 100)
            } finally {
                unmockkObject(NotiflyTimerUtil)
            }
        }

    @Test
    fun `revalidation keeps the existing fetch behavior without changing SDK state`() =
        runTest {
            try {
                withPendingRevalidation(
                    beforeResponse = { NotiflySdkStateManager.setState(NotiflySdkState.FAILED) },
                    assertState = {
                        assertRevalidatedState("stale_campaign", "silver", 2, 100)
                        assertTrue(InAppMessageManager.hasSameUserProperties(mapOf("created_during_fetch" to "server")))
                        assertEquals(NotiflySdkState.FAILED, NotiflySdkStateManager.getState())
                    },
                )
            } finally {
                NotiflySdkStateManager.setState(NotiflySdkState.READY)
            }
        }

    private suspend fun withPendingRevalidation(
        beforeResponse: suspend () -> Unit,
        assertState: () -> Unit,
    ) {
        val initialCampaign = createDummyCampaign(id = "initial_campaign")
        val staleCampaign = createDummyCampaign(id = "stale_campaign")
        val httpClient = NotiflyServiceProvider.getService<IHttpClient>()
        var now = 1_000L
        mockkObject(NotiflyTimerUtil)
        try {
            every { NotiflyTimerUtil.getTimestampMillis() } answers { now }
            coEvery { httpClient.get(any(), any()) } returns createRevalidationResponse(initialCampaign, "silver", 2, 100)
            InAppMessageManager.initialize(context)

            val response = JSONObject(createRevalidationResponse(staleCampaign, "stale", 99, 999).payload!!)
            response
                .getJSONObject("userData")
                .getJSONObject("user_properties")
                .put("created_during_fetch", "server")
            val staleResponse = HttpResponse(200, response.toString())
            coEvery { httpClient.get(any(), any()) } coAnswers {
                beforeResponse()
                staleResponse
            }
            now += 600_001L
            InAppMessageManager.maybeRevalidateCampaigns(context)
            assertState()
        } finally {
            unmockkObject(NotiflyTimerUtil)
        }
    }

    @Test
    fun `revalidation cannot overwrite a newer user refresh`() =
        runTest {
            var externalUserId = "user-a"
            every { NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID) } answers { externalUserId }
            withPendingRevalidation(
                beforeResponse = {
                    externalUserId = "user-b"
                    val httpClient = NotiflyServiceProvider.getService<IHttpClient>()
                    coEvery { httpClient.get(any(), any()) } returns createRevalidationResponse(createDummyCampaign(id = "user_b_campaign"), "user-b", 8, 800)
                    InAppMessageManager.refresh(context, shouldMergeData = false)
                },
                assertState = {
                    assertRevalidatedState("user_b_campaign", "user-b", 8, 800)
                    assertFalse(InAppMessageManager.hasSameUserProperties(mapOf("created_during_fetch" to "server")))
                },
            )
        }

    @Test
    fun `refresh waits for active event processing before replacing state`() =
        runTest {
            assertFalse(
                operationCompletesWhileEventIsProcessing {
                    InAppMessageManager.refresh(context, shouldMergeData = false)
                },
            )
        }

    @Test
    fun `clear user state waits for active event processing`() =
        runTest {
            assertFalse(
                operationCompletesWhileEventIsProcessing {
                    InAppMessageManager.clearUserState()
                },
            )
        }

    @Test
    fun `state revalidation waits for active event processing`() =
        runTest {
            assertFalse(
                operationCompletesWhileEventIsProcessing {
                    mockkObject(NotiflyTimerUtil)
                    try {
                        every { NotiflyTimerUtil.getTimestampMillis() } returns Long.MAX_VALUE
                        InAppMessageManager.maybeRevalidateCampaigns(context)
                    } finally {
                        unmockkObject(NotiflyTimerUtil)
                    }
                },
            )
        }

    @Test
    fun `current event is counted in rolling-day segment evaluation`() =
        runTest {
            val campaign =
                createDummyCampaign(
                    start = 0,
                    segmentInfo =
                        createEventCountSegmentInfo(
                            expectedCount = 1,
                            days = 1,
                        ),
                )
            val state =
                NotiflySyncStateUtil.FetchStateOutput(
                    campaigns = mutableListOf(campaign),
                    eventCounts = mutableListOf(),
                    userData = UserData.getSkeleton(context),
                )

            mockkObject(NotiflySyncStateUtil)
            mockkObject(InAppMessageScheduler)
            try {
                coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
                every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
                every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } just runs

                InAppMessageManager.initialize(context)
                InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                    context = context,
                    eventName = "test_event",
                    externalUserId = null,
                    eventParams = emptyMap(),
                    isInternalEvent = false,
                )

                verify(exactly = 1) { InAppMessageScheduler.schedule(context, campaign, any(), any()) }
            } finally {
                unmockkObject(InAppMessageScheduler)
                unmockkObject(NotiflySyncStateUtil)
            }
        }

    @Test
    fun `scheduling failure does not ingest the current event`() =
        runTest {
            val campaign =
                createDummyCampaign(
                    start = 0,
                    segmentInfo = createEventCountSegmentInfo(expectedCount = 1),
                )
            val state =
                NotiflySyncStateUtil.FetchStateOutput(
                    campaigns = mutableListOf(campaign),
                    eventCounts = mutableListOf(),
                    userData = UserData.getSkeleton(context),
                )

            mockkObject(NotiflySyncStateUtil)
            mockkObject(InAppMessageScheduler)
            try {
                coEvery { NotiflySyncStateUtil.fetchState(context) } returns state
                every { InAppMessageScheduler.getScheduledCampaignIds() } returns emptyList()
                every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } throws IllegalStateException("schedule failed")

                InAppMessageManager.initialize(context)
                assertThrows(IllegalStateException::class.java) {
                    InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                        context = context,
                        eventName = "test_event",
                        externalUserId = null,
                        eventParams = emptyMap(),
                        isInternalEvent = false,
                    )
                }

                every { InAppMessageScheduler.schedule(context, campaign, any(), any()) } just runs
                InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                    context = context,
                    eventName = "test_event",
                    externalUserId = null,
                    eventParams = emptyMap(),
                    isInternalEvent = false,
                )

                verify(exactly = 2) { InAppMessageScheduler.schedule(context, campaign, any(), any()) }
            } finally {
                unmockkObject(InAppMessageScheduler)
                unmockkObject(NotiflySyncStateUtil)
            }
        }

    @Test
    fun `initialize should call setState in order`() =
        runTest {
            // Given
            val eventCounts = listOf(EventIntermediateCounts("2023-06-08", "test_event", 5, mapOf()))
            val userData = UserData.getSkeleton(context)
            val campaigns = listOf(createDummyCampaign())

            val fetchStateOutput =
                NotiflySyncStateUtil.FetchStateOutput(
                    campaigns = campaigns.toMutableList(),
                    eventCounts = eventCounts.toMutableList(),
                    userData = userData,
                )

            mockkObject(NotiflySyncStateUtil)
            coEvery { NotiflySyncStateUtil.fetchState(context) } returns fetchStateOutput

            mockkObject(InAppMessageScheduler)
            every { InAppMessageScheduler.schedule(context, campaigns[0], any(), any()) } just runs

            mockkObject(NotiflySdkStateManager)
            every { NotiflySdkStateManager.setState(any()) } answers { callOriginal() }

            // When
            InAppMessageManager.initialize(context)

            // Then
            verify(exactly = 1) { NotiflySdkStateManager.setState(NotiflySdkState.REFRESHING) }
            verify(exactly = 1) { NotiflySdkStateManager.setState(NotiflySdkState.READY) }
        }
}
