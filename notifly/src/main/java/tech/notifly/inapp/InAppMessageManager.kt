package tech.notifly.inapp

import android.content.Context
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import tech.notifly.application.IApplicationService
import tech.notifly.inapp.models.Campaign
import tech.notifly.inapp.models.EventIntermediateCounts
import tech.notifly.inapp.models.UserData
import tech.notifly.kmp.segment.evaluateSegment
import tech.notifly.kmp.segment.matchesEvent
import tech.notifly.kmp.segment.model.AttributeSnapshot
import tech.notifly.kmp.segment.model.EvaluationContext
import tech.notifly.kmp.segment.model.EventCountRow
import tech.notifly.kmp.segment.model.EventHistory
import tech.notifly.kmp.segment.model.EventSnapshot
import tech.notifly.push.interfaces.IInAppMessageEventListener
import tech.notifly.sdk.NotiflySdkState
import tech.notifly.sdk.NotiflySdkStateManager
import tech.notifly.services.NotiflyServiceProvider
import tech.notifly.storage.NotiflyStorage
import tech.notifly.storage.NotiflyStorageItem
import tech.notifly.utils.Logger
import tech.notifly.utils.N
import tech.notifly.utils.NotiflySyncStateUtil
import tech.notifly.utils.NotiflyTimerUtil
import tech.notifly.utils.NotiflyUserUtil

object InAppMessageManager {
    private const val MINIMUM_CAMPAIGN_REVALIDATION_INTERVAL_MILLIS = 1000 * 60 * 3L // 3 minutes

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    val IS_IN_APP_MESSAGE_SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    var disabled: Boolean = false

    @Volatile
    private var isInitialized = false

    private var campaigns: MutableList<Campaign>? = null
        set(value) =
            run {
                field = value
                campaignLastFetchedAt = NotiflyTimerUtil.getTimestampMillis()
            }

    private lateinit var eventCounts: MutableList<EventIntermediateCounts>
    private lateinit var userData: UserData
    private val eventProcessingLock = Any()

    var campaignRevalidationIntervalMillis: Long = 10 * 60 * 1000L // 10 minutes
        set(value) =
            run {
                if (value < MINIMUM_CAMPAIGN_REVALIDATION_INTERVAL_MILLIS) {
                    Logger.w(
                        "[Notifly] Campaign revalidation interval is less than the minimum value of $MINIMUM_CAMPAIGN_REVALIDATION_INTERVAL_MILLIS. Ignoring.",
                    )
                } else {
                    field = value
                }
            }
    private var campaignLastFetchedAt: Long? = null
    private val shouldRevalidateCampaign: Boolean
        get() =
            campaignLastFetchedAt == null ||
                NotiflyTimerUtil.getTimestampMillis() - campaignLastFetchedAt!! > campaignRevalidationIntervalMillis

    fun disable() {
        disabled = true
    }

    fun enable() {
        disabled = false
    }

    @Throws(NullPointerException::class)
    suspend fun initialize(context: Context) {
        if (disabled) {
            Logger.i("[Notifly] InAppMessage feature is disabled.")
            return
        }

        if (!IS_IN_APP_MESSAGE_SUPPORTED) {
            Logger.i("[Notifly] InAppMessageManager is not supported on this device.")
            return
        }

        try {
            NotiflySdkStateManager.setState(NotiflySdkState.REFRESHING)

            userData = UserData.getSkeleton(context)
            sync(context, shouldMergeData = false, shouldHandleExternalUserIdMismatch = true)
            isInitialized = true

            NotiflySdkStateManager.setState(NotiflySdkState.READY)
        } catch (e: Exception) {
            Logger.e("[Notifly] InAppMessage initialization failed, continuing without in-app messages", e)
            NotiflySdkStateManager.setState(NotiflySdkState.READY)
        }
    }

    @Throws(NullPointerException::class)
    suspend fun refresh(
        context: Context,
        shouldMergeData: Boolean = false,
    ) {
        if (disabled) {
            Logger.i("[Notifly] InAppMessage feature is disabled.")
            return
        }

        if (!IS_IN_APP_MESSAGE_SUPPORTED) {
            Logger.i("[Notifly] InAppMessageManager is not supported on this device.")
            return
        }

        if (!isInitialized) {
            Logger.w("[Notifly] InAppMessageManager is not initialized.")
            return
        }

        sync(context, shouldMergeData)
    }

    suspend fun maybeRevalidateCampaigns(context: Context) {
        if (disabled) {
            Logger.i("[Notifly] InAppMessage feature is disabled.")
            return
        }

        if (!IS_IN_APP_MESSAGE_SUPPORTED) {
            Logger.i("[Notifly] InAppMessageManager is not supported on this device.")
            return
        }

        if (!isInitialized) {
            Logger.w("[Notifly] InAppMessageManager is not initialized.")
            return
        }

        if (shouldRevalidateCampaign) {
            syncCampaignsAndUserProperties(context)
            campaignLastFetchedAt = NotiflyTimerUtil.getTimestampMillis()
        } else {
            Logger.v("[Notifly] Not revalidating campaigns since the interval has not passed.")
        }
    }

    internal fun hasSameUserProperties(params: Map<String, Any?>): Boolean =
        !disabled && IS_IN_APP_MESSAGE_SUPPORTED && isInitialized &&
            params.all { (key, value) -> userData.userProperties.containsKey(key) && userData.userProperties[key] == value }

    fun updateUserProperties(params: Map<String, Any?>) {
        if (disabled) {
            Logger.i("[Notifly] InAppMessage feature is disabled.")
            return
        }

        if (!IS_IN_APP_MESSAGE_SUPPORTED) {
            Logger.i("[Notifly] InAppMessageManager is not supported on this device.")
            return
        }

        if (!isInitialized) {
            Logger.w("[Notifly] InAppMessageManager is not initialized.")
            return
        }

        synchronized(eventProcessingLock) {
            userData.userProperties += params
            Logger.v("[Notifly] Updated user data to $userData")
        }
    }

    private fun isReEligibleCampaign(
        campaignId: String,
        displayTime: Long,
    ): Boolean {
        val hiddenUntil = userData.campaignHiddenUntil[campaignId]?.toLong()
        if (hiddenUntil != null && hiddenUntil < 0) {
            return false // Infinitely hidden
        }

        return (hiddenUntil == null) || (displayTime >= hiddenUntil)
    }

    private fun isTemplateHiddenByUser(
        templateName: String,
        displayTime: Long,
    ): Boolean {
        val userProperties = userData.userProperties

        // Legacy
        if (userProperties["hide_in_app_message_$templateName"] == true) {
            Logger.d("InAppMessageManager: $templateName is hidden by user property.")
            return true
        }

        // New
        userProperties["hide_in_app_message_until_$templateName"]?.let {
            if (it is Int) {
                if (it < 0) return true // Infinitely hidden
                if (displayTime < it.toLong()) return true // Hidden until a certain time
            }
        }

        return false
    }

    fun updateHideUntilData(
        campaignId: String,
        hideUntil: Int,
    ) {
        if (disabled) {
            Logger.i("[Notifly] InAppMessage feature is disabled.")
            return
        }

        if (!IS_IN_APP_MESSAGE_SUPPORTED) {
            Logger.i("[Notifly] InAppMessageManager is not supported on this device.")
            return
        }

        if (!isInitialized) {
            Logger.w("[Notifly] InAppMessageManager is not initialized.")
            return
        }

        try {
            userData.campaignHiddenUntil[campaignId] = hideUntil
            Logger.d("[Notifly] Updating hideUntil to $userData")
        } catch (e: Exception) {
            Logger.e("[Notifly] updateHideUntilData failed", e)
        }
    }

    fun maybeScheduleInAppMessagesAndIngestEvent(
        context: Context,
        eventName: String,
        externalUserId: String?,
        eventParams: Map<String, Any?>,
        isInternalEvent: Boolean,
        segmentationEventParamKeys: List<String>? = null,
    ) {
        if (disabled) {
            Logger.i("[Notifly] InAppMessage feature is disabled.")
            return
        }

        if (!IS_IN_APP_MESSAGE_SUPPORTED) {
            Logger.i("[Notifly] In app message feature is not supported on this device.")
            return
        }

        if (!isInitialized) {
            Logger.w("[Notifly] InAppMessageManager is not initialized.")
            return
        }

        Logger.v(
            "[Notifly] maybeScheduleInAppMessagesAndIngestEvent called with $eventName, $externalUserId, $eventParams, $isInternalEvent, $segmentationEventParamKeys",
        )

        val applicationService = NotiflyServiceProvider.getService<IApplicationService>()
        val sanitizedEventName = sanitizeEventName(eventName, isInternalEvent)
        synchronized(eventProcessingLock) {
            val evaluationAt = NotiflyTimerUtil.getTimestampMillis()
            val kstDate = InAppMessageUtils.getKSTCalendarDateString(timestampMillis = evaluationAt)
            val currentEvent = EventSnapshot(sanitizedEventName, eventParams.toSegmentRecord())
            checkCancellationConditions(currentEvent)
            if (applicationService.isInForeground) {
                Logger.v("[Notifly] App is in foreground. Scheduling in app messages.")
                getCampaignsToSchedule(context, campaigns!!, externalUserId, currentEvent, evaluationAt, kstDate).forEach {
                    Logger.v("[Notifly] Scheduling campaign: $it")
                    InAppMessageScheduler.schedule(context, it, sanitizedEventName, eventParams)
                }
            }
            ingestEventInternal(kstDate, sanitizedEventName, eventParams, segmentationEventParamKeys)
        }
    }

    fun clearUserState() {
        if (!isInitialized) {
            return
        }
        synchronized(eventProcessingLock) {
            eventCounts = mutableListOf()
            userData.apply {
                this.userProperties.clear()
                this.campaignHiddenUntil.clear()
            }
        }
    }

    private fun sanitizeEventName(
        eventName: String,
        isInternalEvent: Boolean,
    ): String = if (isInternalEvent) "${N.INTERNAL_EVENT_PREFIX}$eventName" else eventName

    @Throws(NullPointerException::class)
    private suspend fun sync(
        context: Context,
        shouldMergeData: Boolean,
        shouldHandleExternalUserIdMismatch: Boolean = false,
    ) {
        val syncStateResult = NotiflySyncStateUtil.fetchState(context)

        synchronized(eventProcessingLock) {
            InAppMessageScheduler.descheduleAll()
            campaigns = syncStateResult.campaigns
            eventCounts =
                if (shouldMergeData) {
                    NotiflyUserUtil.mergeEventCounts(eventCounts, syncStateResult.eventCounts)
                } else {
                    syncStateResult.eventCounts
                }
            userData =
                if (shouldMergeData) {
                    userData.merge(syncStateResult.userData)
                } else {
                    syncStateResult.userData
                }
        }

        // DB의 디바이스-유저 매핑 정보와 SDK에 저장된 유저 정보가 다른 경우
        // DB를 Source of Truth로 하여 SDK의 external_user_id를 DB 값으로 변경
        if (shouldHandleExternalUserIdMismatch) {
            val deviceExternalUserId = userData.deviceExternalUserId
            val sdkExternalUserId = NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID)

            if (shouldUpdateSdkExternalUserId(deviceExternalUserId, sdkExternalUserId)) {
                // SDK의 external_user_id를 DB 값으로 변경
                NotiflyStorage.put(context, NotiflyStorageItem.EXTERNAL_USER_ID, deviceExternalUserId)
                sync(context, shouldMergeData = false, shouldHandleExternalUserIdMismatch = false)
                return
            }
        }

        Logger.d("InAppMessageManager fetched user state successfully.")
        Logger.d("campaigns: $campaigns")
        Logger.d("eventCounts: $eventCounts")
        Logger.d("userData: $userData")
    }

    private fun shouldUpdateSdkExternalUserId(
        deviceExternalUserId: String?,
        sdkExternalUserId: String?,
    ): Boolean {
        // SDK가 null인 경우는 앱 재설치 등으로 허용되는 상황이므로 핸들링하지 않음
        if (sdkExternalUserId == null) {
            return false
        }
        // DB가 null인 경우는 다양한 원인(쿼리 에러, 디바이스 미저장 등)으로 인해 실제 값이 null이 아닐 가능성이 있어 핸들링하지 않음
        if (deviceExternalUserId == null) {
            return false
        }
        // 두 값이 같은 경우는 정상적인 상황
        if (deviceExternalUserId == sdkExternalUserId) {
            return false
        }
        return true
    }

    private suspend fun syncCampaignsAndUserProperties(context: Context) {
        try {
            val externalUserId = NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID)
            val fetched = NotiflySyncStateUtil.fetchState(context)
            synchronized(eventProcessingLock) {
                if (NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID) != externalUserId) {
                    return
                }
                InAppMessageScheduler.descheduleAll()
                campaigns = fetched.campaigns
                // Fill missing keys using the current local state, preserving explicit nulls too.
                for ((key, value) in fetched.userData.userProperties) {
                    if (!userData.userProperties.containsKey(key)) {
                        userData.userProperties[key] = value
                    }
                }
            }
        } catch (e: Exception) {
            Logger.e("Failed to fetch campaigns and user properties, keeping cached data", e)
        }
    }

    private fun ingestEventInternal(
        kstDate: String,
        eventName: String,
        eventParams: Map<String, Any?>,
        segmentationEventParamKeys: List<String>? = null,
    ) {
        val keyField = segmentationEventParamKeys?.getOrNull(0)
        val valueField = keyField?.let { eventParams[keyField] }

        val predicate: (EventIntermediateCounts) -> Boolean = { row ->
            if (keyField != null && valueField != null) {
                row.dt == kstDate && row.name == eventName && row.eventParams[keyField] == valueField
            } else {
                row.dt == kstDate && row.name == eventName
            }
        }
        val index = eventCounts.indexOfFirst(predicate)
        if (index != -1) {
            // If an existing row is found, increase the count by 1
            val row = eventCounts[index]
            eventCounts[index] = row.copy(count = row.count + 1)
        } else {
            // If no existing row is found, create a new entry
            eventCounts.add(
                EventIntermediateCounts(
                    dt = kstDate,
                    name = eventName,
                    count = 1,
                    eventParams = eventParams,
                ),
            )
        }
    }

    private fun getCampaignsToSchedule(
        context: Context,
        campaigns: List<Campaign>,
        externalUserId: String?,
        event: EventSnapshot,
        evaluationAt: Long,
        kstDate: String,
    ): List<Campaign> {
        val now = evaluationAt / 1_000
        val evaluationContext by lazy(LazyThreadSafetyMode.NONE) {
            EvaluationContext(
                evaluationAt = evaluationAt,
                user = AttributeSnapshot(userData.userProperties.toSegmentRecord()),
                userMetadata =
                    AttributeSnapshot(
                        mapOf(
                            // Read the current identity while holding the same lock as the user state.
                            "external_user_id" to NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID),
                            "random_bucket_number" to userData.randomBucketNumber,
                        ),
                    ),
                device =
                    AttributeSnapshot(
                        mapOf(
                            "platform" to userData.platform,
                            "os_version" to userData.osVersion,
                            "app_version" to userData.appVersion,
                            "sdk_version" to userData.sdkVersion,
                            "sdk_type" to userData.sdkType,
                        ),
                    ),
                event = event,
                eventHistory = buildEventHistory(campaigns, event.name, kstDate),
            )
        }
        return filterCampaignsWithUniqueDelays(
            campaigns.filter {
                evaluateCampaignVisibility(it, externalUserId, event, now) && evaluateSegment(it.segment, evaluationContext)
            },
        )
    }

    private fun buildEventHistory(
        campaigns: List<Campaign>,
        currentEventName: String,
        kstDate: String,
    ): Map<String, EventHistory> {
        val rowsByEvent = mutableMapOf<String, MutableList<EventCountRow>>()
        for (campaign in campaigns) {
            for (name in campaign.segmentEventNames) {
                rowsByEvent.getOrPut(name) { mutableListOf() }
            }
        }
        if (rowsByEvent.isEmpty()) return emptyMap()
        for (row in eventCounts) {
            rowsByEvent[row.name]?.add(EventCountRow(row.dt, row.count.toLong()))
        }
        // Campaigns are evaluated before ingestion. The snapshot includes that occurrence once.
        rowsByEvent[currentEventName]?.add(EventCountRow(kstDate, 1))
        // Legacy user-state has no coverage metadata. Keep treating its rows and local counts as complete.
        return rowsByEvent.mapValues { (_, rows) -> EventHistory(rows, allTime = true) }
    }

    private fun filterCampaignsWithUniqueDelays(campaigns: List<Campaign>): List<Campaign> {
        if (campaigns.size <= 1) {
            return campaigns
        }

        val sortedCampaigns = campaigns.sorted()
        val result = mutableListOf(sortedCampaigns[0])

        var seenDelay = sortedCampaigns[0].delay ?: 0
        for (idx in 1 until sortedCampaigns.size) {
            val campaign = sortedCampaigns[idx]
            val delay = campaign.delay ?: 0

            if (delay != seenDelay) {
                result.add(campaign)
                seenDelay = delay
            }
        }

        return result
    }

    private fun evaluateCampaignVisibility(
        campaign: Campaign,
        externalUserId: String?,
        event: EventSnapshot,
        now: Long,
    ): Boolean {
        val templateName = campaign.message.templateName ?: return false
        if (campaign.start > now || (campaign.end != null && campaign.end < now)) return false
        if (!matchesEvent(campaign.triggeringPredicates, event)) return false

        if (campaign.testing) {
            if (externalUserId == null) return false
            if (externalUserId !in campaign.whitelist!!) return false
        }

        val displayTime = now + (campaign.delay ?: 0).toLong()
        return isReEligibleCampaign(campaign.id, displayTime) && !isTemplateHiddenByUser(templateName, displayTime)
    }

    private fun checkCancellationConditions(event: EventSnapshot) {
        val scheduledCampaignIds = InAppMessageScheduler.getScheduledCampaignIds()
        if (scheduledCampaignIds.isEmpty()) return

        val currentCampaigns = campaigns ?: return
        for (campaignId in scheduledCampaignIds) {
            val campaign = currentCampaigns.find { it.id == campaignId } ?: continue
            val predicates = campaign.cancellationPredicates ?: continue
            if (matchesEvent(predicates, event)) InAppMessageScheduler.deschedule(campaignId)
        }
    }

    private val eventListeners = mutableListOf<IInAppMessageEventListener>()

    fun addEventListener(listener: IInAppMessageEventListener) {
        eventListeners.add(listener)
    }

    fun removeAllEventListeners() = eventListeners.clear()

    internal fun dispatchInAppMessageEvent(
        eventName: String,
        eventParams: Map<String, Any?>?,
    ) {
        eventListeners.forEach {
            it.handleEvent(eventName, eventParams)
        }
    }
}
