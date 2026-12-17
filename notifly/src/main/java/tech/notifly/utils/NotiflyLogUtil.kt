package tech.notifly.utils

import android.content.Context
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import tech.notifly.Notifly
import tech.notifly.application.IApplicationService
import tech.notifly.http.IHttpClient
import tech.notifly.inapp.InAppMessageManager
import tech.notifly.sdk.NotiflySdkInfo
import tech.notifly.sdk.NotiflySdkWrapperInfo
import tech.notifly.services.NotiflyServiceProvider
import tech.notifly.storage.NotiflyStorage
import tech.notifly.storage.NotiflyStorageItem
import tech.notifly.utils.NotiflyIdUtil.Namespace

object NotiflyLogUtil {
    private const val LOG_EVENT_URI = "https://e.notifly.tech/records"
    private const val MAX_RETRY_COUNT = 3

    private fun <K, V, R> deepMapValues(
        input: Map<K, V>,
        transform: (V) -> R,
    ): Map<K, R> =
        input.mapValues { (_, value) ->
            when (value) {
                is Map<*, *> -> deepMapValues(value as Map<K, V>, transform)
                is Collection<*> -> value.map { deepMapValues(mapOf(0 to it as V), transform)[0] }
                else -> transform(value)
            }
        } as Map<K, R>

    fun logEventNonBlocking(
        context: Context,
        eventName: String,
        eventParams: Map<String, Any?> = emptyMap(),
        segmentationEventParamKeys: List<String>? = null,
        isInternalEvent: Boolean = false,
    ) = logEventNonBlocking(
        context,
        eventName,
        eventParams,
        segmentationEventParamKeys,
        isInternalEvent,
        Notifly.shouldUploadEvent(isInternalEvent),
    )

    internal fun logEventNonBlocking(
        context: Context,
        eventName: String,
        eventParams: Map<String, Any?>,
        segmentationEventParamKeys: List<String>?,
        isInternalEvent: Boolean,
        shouldUpload: Boolean,
    ) {
        GlobalScope.launch {
            try {
                logEvent(
                    context,
                    eventName,
                    eventParams,
                    segmentationEventParamKeys,
                    isInternalEvent,
                    shouldUpload,
                )
            } catch (e: Exception) {
                Logger.e("[Notifly] Failed logging the event. $e")
            }
        }
    }

    suspend fun logEvent(
        context: Context,
        eventName: String,
        eventParams: Map<String, Any?> = emptyMap(),
        segmentationEventParamKeys: List<String>? = null,
        isInternalEvent: Boolean = false,
    ) = logEvent(
        context,
        eventName,
        eventParams,
        segmentationEventParamKeys,
        isInternalEvent,
        Notifly.shouldUploadEvent(isInternalEvent),
    )

    internal suspend fun logEvent(
        context: Context,
        eventName: String,
        eventParams: Map<String, Any?>,
        segmentationEventParamKeys: List<String>?,
        isInternalEvent: Boolean,
        shouldUpload: Boolean,
    ) {
        if (eventName.isEmpty()) {
            Logger.e("[Notifly] eventName must be provided.")
            return
        }

        val externalUserId = NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID)
        val applicationService = NotiflyServiceProvider.getService<IApplicationService>()

        if (applicationService.current != null) {
            Logger.v("[Notifly] Consider scheduling in app messages.")
            Logger.v("$eventName, $externalUserId, $eventParams, $isInternalEvent, $segmentationEventParamKeys")
            InAppMessageManager.maybeScheduleInAppMessagesAndIngestEvent(
                context,
                eventName,
                externalUserId,
                eventParams,
                isInternalEvent,
                segmentationEventParamKeys,
            )
        }

        if (!shouldUpload) return

        /**
         * Required Parameters:
         * - Cognito ID Token: invalidate once when not found
         * - User ID: [NotiflyAuthUtil.getNotiflyUserId] ensures non-null
         * - Project ID: throw if null
         * - Event ID: [NotiflyIdUtil.generateEventId] ensures non-null
         * - Unique ID: non-null is ensured by native-level API
         * - Device ID: non-null is ensured by native-level API
         * - FCM Token: nullable if sdk-caller did not integrate nor set FCM and its token.
         */
        logEventInternal(
            context,
            eventName,
            eventParams,
            segmentationEventParamKeys,
            isInternalEvent,
        )
    }

    private suspend fun logEventInternal(
        context: Context,
        eventName: String,
        eventParams: Map<String, Any?> = emptyMap(),
        segmentationEventParamKeys: List<String>? = null,
        isInternalEvent: Boolean = false,
    ) {
        val notiflyCognitoIdToken: String =
            NotiflyStorage.get(context, NotiflyStorageItem.COGNITO_ID_TOKEN)
                ?: NotiflyAuthUtil.invalidateCognitoIdToken(context) // invalidate if not set
        val notiflyUserId: String = NotiflyAuthUtil.getNotiflyUserId(context)
        val notiflyExternalUserId: String? =
            NotiflyStorage.get(context, NotiflyStorageItem.EXTERNAL_USER_ID)
        val notiflyProjectId: String =
            NotiflyStorage.get(context, NotiflyStorageItem.PROJECT_ID)
                ?: throw IllegalStateException("[Notifly] Required parameter <Project ID> is missing")

        val externalDeviceId: String = NotiflyDeviceUtil.getExternalDeviceId(context)
        val notiflyEventId = NotiflyIdUtil.generateEventId()
        val notiflyDeviceId =
            NotiflyIdUtil.generate(Namespace.NAMESPACE_DEVICE_ID, externalDeviceId)

        val osVersion: String = NotiflyDeviceUtil.getOsVersion()
        val appVersion: String = NotiflyDeviceUtil.getAppVersion(context)
        val fcmToken: String? = NotiflyFirebaseUtil.getFcmToken()
        if (fcmToken == null) {
            Logger.w("[Notifly] Required parameter <FCM Token> is missing")
        }

        val requestBody =
            createRequestBody(
                notiflyUserId,
                notiflyEventId,
                eventName,
                notiflyDeviceId,
                externalDeviceId,
                fcmToken,
                isInternalEvent,
                segmentationEventParamKeys,
                notiflyProjectId,
                osVersion,
                appVersion,
                notiflyExternalUserId,
                eventParams,
            )

        postEventWithRetry(context, notiflyCognitoIdToken, requestBody)
    }

    private suspend fun postEventWithRetry(
        context: Context,
        cognitoIdToken: String,
        requestBody: JSONObject,
        retryCount: Int = 0,
    ) {
        val httpClient = NotiflyServiceProvider.getService<IHttpClient>()
        val response =
            httpClient.post(
                LOG_EVENT_URI,
                requestBody,
                mapOf(
                    "Authorization" to cognitoIdToken,
                ),
            )

        if (!response.isSuccess && retryCount < MAX_RETRY_COUNT) {
            Logger.e("[NotiflyLogUtil] Failed to log event. Response: ${response.statusCode}, ${response.payload}, ${response.throwable}")
            val latestCognitoIdToken =
                NotiflyStorage.get(context, NotiflyStorageItem.COGNITO_ID_TOKEN)
                    ?: NotiflyAuthUtil.invalidateCognitoIdToken(context)
            postEventWithRetry(context, latestCognitoIdToken, requestBody, retryCount + 1)
        } else if (!response.isSuccess) {
            Logger.e("[NotiflyLogUtil] Failed to log event. Response: ${response.statusCode}, ${response.payload}, ${response.throwable}")
        } else {
            Logger.d("[NotiflyLogUtil] Event logged. Response: ${response.statusCode}, ${response.payload}, ${response.throwable}")
        }
    }

    private fun createRequestBody(
        notiflyUserId: String,
        eventId: String,
        eventName: String,
        notiflyDeviceId: String,
        externalDeviceId: String,
        deviceToken: String?,
        isInternalEvent: Boolean,
        segmentationEventParamKeys: List<String>?,
        prjId: String,
        osVersion: String,
        appVersion: String,
        externalUserId: String?,
        eventParams: Map<String, Any?>,
    ): JSONObject {
        val sdkVersion = NotiflySdkWrapperInfo.getSdkVersion() ?: NotiflySdkInfo.getSdkVersion()
        val sdkType =
            NotiflySdkWrapperInfo.getSdkType()?.toLowerCaseName() ?: NotiflySdkInfo.getSdkType()

        // Replace any null values in eventParams with JSONObject.NULL
        val sanitizedParams = deepMapValues(eventParams) { it ?: JSONObject.NULL }

        val data =
            JSONObject()
                .put("event_params", JSONObject(sanitizedParams))
                .put("id", eventId)
                .put("name", eventName)
                .put("notifly_user_id", notiflyUserId)
                .put("time", NotiflyTimerUtil.getTimestampMicros())
                .put("notifly_device_id", notiflyDeviceId)
                .put("external_device_id", externalDeviceId)
                .put(
                    "device_token",
                    if (deviceToken.isNullOrEmpty()) JSONObject.NULL else deviceToken,
                ).put("is_internal_event", isInternalEvent)
                .put(
                    "segmentation_event_param_keys",
                    if (segmentationEventParamKeys.isNullOrEmpty()) {
                        JSONObject.NULL
                    } else {
                        JSONArray(
                            segmentationEventParamKeys,
                        )
                    },
                ).put("project_id", prjId)
                .put("platform", NotiflyDeviceUtil.getPlatform())
                .put("os_version", osVersion)
                .put("app_version", appVersion)
                .put("sdk_version", sdkVersion)
                .put(
                    "sdk_type",
                    sdkType,
                ).put(
                    "external_user_id",
                    if (externalUserId.isNullOrEmpty()) JSONObject.NULL else externalUserId,
                )

        val record = JSONObject().put("data", data.toString()).put("partitionKey", notiflyDeviceId)
        val records = JSONArray().put(record)

        val body = JSONObject().put("records", records)

        return body
    }
}
