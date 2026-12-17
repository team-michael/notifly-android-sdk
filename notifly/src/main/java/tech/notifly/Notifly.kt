package tech.notifly

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import tech.notifly.application.ApplicationService
import tech.notifly.application.BaseApplicationLifecycleHandler
import tech.notifly.application.IApplicationService
import tech.notifly.command.CommandDispatcher
import tech.notifly.command.models.SetUserIdCommand
import tech.notifly.command.models.SetUserIdPayload
import tech.notifly.command.models.SetUserPropertiesCommand
import tech.notifly.command.models.SetUserPropertiesPayload
import tech.notifly.command.models.TrackEventCommand
import tech.notifly.command.models.TrackEventPayload
import tech.notifly.http.HttpClientOptions
import tech.notifly.http.IHttpClient
import tech.notifly.http.impl.HttpClient
import tech.notifly.http.impl.HttpConnectionFactory
import tech.notifly.inapp.InAppMessageManager
import tech.notifly.kmp.user.UserPropertyKeyPolicy
import tech.notifly.push.PushNotificationManager
import tech.notifly.push.interfaces.IInAppMessageEventListener
import tech.notifly.push.interfaces.INotificationClickListener
import tech.notifly.push.interfaces.INotificationInterceptor
import tech.notifly.push.interfaces.IPushClickURLHandler
import tech.notifly.sdk.ISdkLifecycleListener
import tech.notifly.sdk.NotiflySdkControlToken
import tech.notifly.sdk.NotiflySdkInfo
import tech.notifly.sdk.NotiflySdkPrefs
import tech.notifly.sdk.NotiflySdkState
import tech.notifly.sdk.NotiflySdkStateManager
import tech.notifly.sdk.NotiflySdkWrapperInfo
import tech.notifly.sdk.NotiflySdkWrapperType
import tech.notifly.services.NotiflyServiceProvider
import tech.notifly.sse.SSEClient
import tech.notifly.sse.SSEController
import tech.notifly.storage.NotiflyStorage
import tech.notifly.storage.NotiflyStorageItem
import tech.notifly.utils.Logger
import tech.notifly.utils.N
import tech.notifly.utils.NotiflyAuthUtil
import tech.notifly.utils.NotiflyDeviceUtil
import tech.notifly.utils.NotiflyIdUtil
import tech.notifly.utils.NotiflyUserUtil
import tech.notifly.utils.NotiflyUtil

object Notifly {
    private var isInitialized: Boolean = false
    private val initLock: Any = Any()

    @Volatile
    private var customEventUploadEnabled = true

    @JvmStatic
    val preferences = NotiflySdkPrefs

    /**
     * Initialize Notifly SDK from the context.
     * @param context The context of the application.
     * @param projectId The project ID of the Notifly project.
     * @param username Provided username of the Notifly Project.
     */
    @JvmStatic
    fun initialize(
        context: Context,
        projectId: String,
        username: String,
    ) {
        if (!NotiflyUtil.isValidProjectId(projectId)) {
            Logger.e("Invalid project ID. Please check your project ID.")
            return
        }
        // Background initialization and legacy authentication still require a stored value.
        storeProjectMetadata(context, projectId, username, username)
        initializeWithContext(context)
    }

    /**
     * Initialize Notifly SDK from the context.
     * @param password Ignored. Kept for compatibility with existing integrations.
     */
    @JvmStatic
    @Deprecated(
        message = "Use initialize(context, projectId, username). The password parameter is ignored.",
        replaceWith = ReplaceWith("initialize(context, projectId, username)"),
    )
    @Suppress("UNUSED_PARAMETER")
    fun initialize(
        context: Context,
        projectId: String,
        username: String,
        password: String,
    ) = initialize(context, projectId, username)

    /**
     * Initialize Notifly SDK from the context.
     * This method assumes that the project metadata is already stored in the storage.
     *
     * DO NOT CALL THIS METHOD DIRECTLY.
     */
    fun initializeWithContext(context: Context): Boolean {
        synchronized(initLock) {
            if (isInitialized) {
                Logger.d("Notifly SDK is already initialized. Skipping initialization.")
                return true
            }

            try {
                val projectId = NotiflyStorage.get(context, NotiflyStorageItem.PROJECT_ID)
                val username = NotiflyStorage.get(context, NotiflyStorageItem.USERNAME)
                val password = NotiflyStorage.get(context, NotiflyStorageItem.PASSWORD)

                if (projectId.isNullOrEmpty() || username.isNullOrEmpty() || password.isNullOrEmpty()) {
                    Logger.e("Project metadata is missing.")
                    isInitialized = false
                    return false
                }

                val applicationService = ApplicationService()
                val httpClient =
                    HttpClient(HttpConnectionFactory(), HttpClientOptions(120000, 60000))

                NotiflyServiceProvider.register(IApplicationService::class.java, applicationService)
                NotiflyServiceProvider.register(IHttpClient::class.java, httpClient)

                applicationService.addApplicationLifecycleHandler(
                    object :
                        BaseApplicationLifecycleHandler() {
                        override fun onFocus(first: Boolean) {
                            CoroutineScope(Dispatchers.IO).launch {
                                if (first) {
                                    initializeInAppMessageManagerAndStartSession(context)
                                } else {
                                    InAppMessageManager.maybeRevalidateCampaigns(context)
                                }
                                ensureSseControllerStarted(context) { applicationService.isInForeground }
                            }
                        }

                        override fun onUnfocused() {
                            pauseSseController()
                        }
                    },
                )
                applicationService.start(context)

                NotiflySdkStateManager.addSdkLifecycleListener(
                    object : ISdkLifecycleListener {
                        override fun onStateChanged(
                            prevState: NotiflySdkState,
                            newState: NotiflySdkState,
                        ) {
                            if (prevState == NotiflySdkState.REFRESHING && newState == NotiflySdkState.READY) {
                                CoroutineScope(Dispatchers.IO).launch {
                                    ensureSseControllerStarted(context) { applicationService.isInForeground }
                                }
                            }
                        }
                    },
                )
                NotiflySdkStateManager.addSdkLifecycleListener(CommandDispatcher)
                NotiflySdkStateManager.setState(NotiflySdkState.READY)

                isInitialized = true
                return true
            } catch (e: Exception) {
                Logger.e("Notifly initialization failed:", e)
                NotiflySdkStateManager.setState(NotiflySdkState.FAILED)

                isInitialized = false
                return false
            }
        }
    }

    private fun storeProjectMetadata(
        context: Context,
        projectId: String,
        username: String,
        password: String,
    ) {
        NotiflyStorage.put(context, NotiflyStorageItem.PROJECT_ID, projectId)
        NotiflyStorage.put(context, NotiflyStorageItem.USERNAME, username)
        NotiflyStorage.put(context, NotiflyStorageItem.PASSWORD, password)
    }

    private suspend fun initializeInAppMessageManagerAndStartSession(context: Context) {
        try {
            // Start Session
            // Set Required Properties from User
            InAppMessageManager.initialize(context)
        } catch (e: Exception) {
            Logger.e("Failed to initialize in app message manager:", e)
        }

        try {
            NotiflyUserUtil.sessionStart(context)
        } catch (e: Exception) {
            Logger.e("Failed to start session:", e)
        }
    }

    private val sseLock = Any()
    private var sseController: SSEController? = null
    private var sseControllerProjectId: String? = null
    private var sseControllerUserId: String? = null

    private suspend fun ensureSseControllerStarted(
        context: Context,
        canConnect: () -> Boolean,
    ) {
        try {
            val projectId = NotiflyStorage.get(context, NotiflyStorageItem.PROJECT_ID)
            if (projectId.isNullOrEmpty()) return

            val userId =
                try {
                    NotiflyAuthUtil.getNotiflyUserId(context)
                } catch (e: Exception) {
                    Logger.d("[sse] user id not resolvable yet: ${e.message}")
                    return
                }

            val existing: SSEController? =
                synchronized(sseLock) {
                    if (sseController != null &&
                        sseControllerProjectId == projectId &&
                        sseControllerUserId == userId
                    ) {
                        sseController
                    } else {
                        null
                    }
                }
            if (existing != null) {
                existing.start()
                return
            }
            stopSseController()

            val externalDeviceId = NotiflyDeviceUtil.getExternalDeviceId(context)
            val deviceId =
                NotiflyIdUtil.generate(
                    NotiflyIdUtil.Namespace.NAMESPACE_DEVICE_ID,
                    externalDeviceId,
                )

            val sdkVersionHeader = "notifly/android/${NotiflySdkInfo.getSdkVersion()}"

            val client =
                SSEClient(
                    projectId = projectId,
                    notiflyUserId = userId,
                    deviceId = deviceId,
                    baseUrl = SSE_BASE_URL,
                    sdkVersionHeader = sdkVersionHeader,
                    tokenProvider = {
                        NotiflyStorage.get(context, NotiflyStorageItem.COGNITO_ID_TOKEN)
                            ?: NotiflyAuthUtil.invalidateCognitoIdToken(context)
                    },
                )
            val controller =
                SSEController(
                    sseClient = client,
                    onSyncRequested = { completion ->
                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                InAppMessageManager.refresh(context, shouldMergeData = true)
                            } catch (e: Exception) {
                                Logger.e("[sse] sync fetch failed", e)
                            } finally {
                                completion()
                            }
                        }
                    },
                    onServerEventTriggered = { name, params ->
                        Logger.d("[sse] server-event received: $name params=$params")
                    },
                    canConnect = canConnect,
                )
            val installed =
                synchronized(sseLock) {
                    if (sseController == null) {
                        sseController = controller
                        sseControllerProjectId = projectId
                        sseControllerUserId = userId
                        true
                    } else {
                        false
                    }
                }
            if (installed) controller.start()
        } catch (e: Throwable) {
            Logger.e("[sse] ensureSseControllerStarted failed", e)
        }
    }

    private fun stopSseController() {
        try {
            val previous: SSEController? =
                synchronized(sseLock) {
                    val c = sseController
                    sseController = null
                    sseControllerProjectId = null
                    sseControllerUserId = null
                    c
                }
            previous?.stop()
        } catch (e: Throwable) {
            Logger.e("[sse] stopSseController failed", e)
        }
    }

    /**
     * Transport 만 끊는다. controller / client 인스턴스는 유지되어 lastEventId 가 보존된다.
     * BG 진입처럼 같은 user 로 곧 재개될 때 사용한다.
     */
    private fun pauseSseController() {
        try {
            val current: SSEController? = synchronized(sseLock) { sseController }
            current?.pause()
        } catch (e: Throwable) {
            Logger.e("[sse] pauseSseController failed", e)
        }
    }

    private const val SSE_BASE_URL = "https://api.notifly.tech"

    /**
     * Sets the user ID for the current user.
     * If the user ID is null, the user ID will be cleared.
     *
     * @param context The context of the application.
     * @param userId The user ID of the current user.
     */
    @JvmStatic
    @JvmOverloads
    fun setUserId(
        context: Context,
        userId: String? = null,
    ) {
        CommandDispatcher.dispatch(
            SetUserIdCommand(
                SetUserIdPayload(
                    context = context,
                    userId = userId,
                ),
            ),
        )
    }

    /**
     * Disables in-app message.
     * In-app message will not be shown after this method is called.
     * Generally you don't need to call this method.
     * Consider disabling in-app message when your application is webview-based and you want to expose in-browser messages (in-web messages).
     */
    @JvmStatic
    fun disableInAppMessage() {
        InAppMessageManager.disable()
    }

    /**
     * Sets the user properties for the current user.
     * User properties are key-value pairs that can be used to segment users.
     * Custom keys support only ASCII letters, digits, and underscores. Invalid keys
     * produce a warning without blocking the call. Built-in and official integration keys are exempt.
     *
     * Calls are skipped if every supplied key and value matches the available local user state
     * and less than 5 seconds have elapsed since the last user-property send attempt.
     * Skipped calls do not extend the window. First calls, changed values, and calls at or after
     * 5 seconds follow the normal send path. Changing or removing the user ID resets the window.
     * The window starts when an event is handed to the send path, regardless of server confirmation.
     * Comparison requires in-app messaging to be enabled, supported, and initialized.
     * Local user state may not yet reflect changes made through other APIs.
     *
     * There are special property keys that are reserved for specific purposes:
     * - `$phone_number`: The phone number of the user. You can also use `setPhoneNumber` method to set this property.
     * - `$email`: The email address of the user. You can also use `setEmail` method to set this property.
     * - `$timezone`: The timezone ID of the user. You can also use `setTimezone` method to set this property.
     *
     * @param context The context of the application.
     * @param params The user properties to set.
     */
    @JvmStatic
    fun setUserProperties(
        context: Context,
        params: Map<String, Any?>,
    ) {
        if (params.isEmpty()) {
            Logger.w("Empty user properties. Please provide at least one user property.")
            return
        }
        if (params[N.KEY_TIMEZONE_PROPERTY] != null) {
            val timezone = params[N.KEY_TIMEZONE_PROPERTY] as? String
            if (timezone == null || !NotiflyUtil.isValidTimezoneId(timezone)) {
                Logger.w("Invalid timezone ID $timezone. Please check your timezone ID. Omitting timezone property.")
                val newParams =
                    params.toMutableMap().apply {
                        remove(N.KEY_TIMEZONE_PROPERTY)
                    }
                return setUserProperties(context, newParams)
            }
        }
        UserPropertyKeyPolicy.warningMessage(params.keys.toTypedArray())?.let { warning ->
            Logger.w(warning)
        }
        CommandDispatcher.dispatch(
            SetUserPropertiesCommand(
                SetUserPropertiesPayload(
                    context = context,
                    params = params,
                ),
            ),
        )
    }

    /**
     * Sets the phone number of the current user.
     * This is a convenience method for setting the phone number user property.
     * You can also use `setUserProperties` method with `$phone_number` key to set the phone number.
     *
     * @param context The context of the application.
     * @param phoneNumber The phone number of the user.
     */
    @JvmStatic
    fun setPhoneNumber(
        context: Context,
        phoneNumber: String,
    ) {
        setUserProperties(
            context,
            mapOf(
                N.KEY_PHONE_NUMBER_PROPERTY to phoneNumber,
            ),
        )
    }

    /**
     * Sets the email address of the current user.
     * This is a convenience method for setting the email user property.
     * You can also use `setUserProperties` method with `$email` key to set the email.
     *
     * @param context The context of the application.
     * @param email The email address of the user.
     */
    @JvmStatic
    fun setEmail(
        context: Context,
        email: String,
    ) {
        setUserProperties(
            context,
            mapOf(
                N.KEY_EMAIL_PROPERTY to email,
            ),
        )
    }

    /**
     * Sets the timezone ID of the current user.
     * This is a convenience method for setting the timezone user property.
     * You can also use `setUserProperties` method with `$timezone` key to set the timezone.
     *
     * @param context The context of the application.
     * @param timezone
     * The timezone ID of the user. For example, "Asia/Seoul".
     * Invalid timezone IDs will be ignored.
     * See [IANA Timezone Database](https://www.iana.org/time-zones) for the list of valid timezone IDs.
     */
    @JvmStatic
    fun setTimezone(
        context: Context,
        timezone: String,
    ) {
        setUserProperties(
            context,
            mapOf(
                N.KEY_TIMEZONE_PROPERTY to timezone,
            ),
        )
    }

    /**
     * Controls custom event uploads. You can call this before [initialize]. The setting lives
     * in memory across user changes and defaults to true each time the app process starts.
     *
     * Each [trackEvent] call keeps its upload decision, including any retries. Re-enabling
     * uploads never sends events skipped while disabled. Skipped events do not contribute
     * to server-side segments, journeys, or conversions.
     *
     * Local counts, in-app message triggers and cancellations, and SDK-generated events
     * continue as usual. Server-rendered popups may still send the triggering event name
     * and parameters to the rendering service.
     *
     * @param enabled Whether to upload subsequent custom events.
     */
    @JvmStatic
    fun setEventLoggingEnabled(enabled: Boolean) {
        customEventUploadEnabled = enabled
    }

    internal fun shouldUploadEvent(isInternalEvent: Boolean): Boolean = isInternalEvent || customEventUploadEnabled

    /**
     * Tracks an event with the given event name and event parameters.
     * Event parameters are key-value pairs that can be used to provide additional information about the event.
     * See [setEventLoggingEnabled] to control uploads.
     *
     * @param context The context of the application.
     * @param eventName The name of the event.
     * @param eventParams The event parameters.
     * @param segmentationEventParamKeys
     * The keys to segment the event parameters. Currently limited to single key only.
     * If the key is provided, you can perform the advanced event-based segmentation with the parameter.
     */
    @JvmStatic
    @JvmOverloads
    fun trackEvent(
        context: Context,
        eventName: String,
        eventParams: Map<String, Any?> = emptyMap(),
        segmentationEventParamKeys: List<String>? = null,
    ) {
        CommandDispatcher.dispatch(
            TrackEventCommand(
                TrackEventPayload(
                    context = context,
                    eventName = eventName,
                    eventParams = eventParams,
                    segmentationEventParamKeys = segmentationEventParamKeys,
                    isInternalEvent = false,
                ),
            ),
        )
    }

    /**
     * Sets the URL handler for Notifly push notification taps.
     *
     * Register or clear the handler on the main thread. Register in `Application.onCreate`
     * to handle taps that launch the app. The SDK calls the handler synchronously and tracks
     * the click regardless of its return value.
     *
     * @param handler The new handler, or null to restore default URL handling.
     */
    @JvmStatic
    fun setPushClickURLHandler(handler: IPushClickURLHandler?) {
        PushNotificationManager.setClickURLHandler(handler)
    }

    /**
     * Adds listener for push notification click event.
     * @param listener The listener to add.
     */
    @JvmStatic
    fun addNotificationClickListener(listener: INotificationClickListener) {
        PushNotificationManager.addClickListener(listener)
    }

    /**
     * Adds interceptor to manipulate push notification before display.
     * @param interceptor The interceptor to add.
     */
    @JvmStatic
    fun addNotificationInterceptor(interceptor: INotificationInterceptor) {
        PushNotificationManager.addInterceptor(interceptor)
    }

    /**
     * Adds listener for in app message event.
     * @param listener The listener to add.
     */
    @JvmStatic
    fun addInAppMessageEventListener(listener: IInAppMessageEventListener) {
        InAppMessageManager.addEventListener(listener)
    }

    /**
     * Sets the log level for the Notifly SDK.
     * @param level The log level to set.
     */
    @JvmStatic
    fun setLogLevel(level: Int) {
        Logger.setLogLevel(level)
    }

    /**
     * Returns the Notifly user ID for the current user.
     *
     * @param context The current application context
     * @return A string representing the Notifly user ID
     */
    @JvmStatic
    suspend fun getNotiflyUserId(context: Context): String = NotiflyAuthUtil.getNotiflyUserId(context)

    /**
     * This is the internal method for setting the SDK version.
     * This method is not intended to be called by the client.
     *
     * DO NOT CALL THIS METHOD DIRECTLY.
     */
    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    fun setSdkVersion(
        token: NotiflySdkControlToken,
        version: String,
    ) {
        NotiflySdkWrapperInfo.setSdkVersion(version)
    }

    /**
     * This is the internal method for setting the SDK type.
     * This method is not intended to be called by the client.
     *
     * DO NOT CALL THIS METHOD DIRECTLY.
     */
    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    fun setSdkType(
        token: NotiflySdkControlToken,
        type: NotiflySdkWrapperType,
    ) {
        NotiflySdkWrapperInfo.setSdkType(type)
    }
}
