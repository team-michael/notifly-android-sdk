import android.content.Context
import android.content.SharedPreferences
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifySequence
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import tech.notifly.Notifly
import tech.notifly.command.CommandDispatcher
import tech.notifly.command.models.SetUserIdCommand
import tech.notifly.command.models.SetUserIdPayload
import tech.notifly.command.models.TrackEventCommand
import tech.notifly.command.models.TrackEventPayload
import tech.notifly.sdk.NotiflySdkState
import tech.notifly.sdk.NotiflySdkStateManager
import tech.notifly.utils.NotiflyLogUtil
import tech.notifly.utils.NotiflyUserUtil

class CommandsTest {
    private lateinit var context: Context

    @Before
    fun setup() {
        context = mockk<Context>()
        setupSharedPreferences()
        setupLog()

        // call remove user id to initialize user id context for sdkManager
        val payload = SetUserIdPayload(context, null)
        val command = SetUserIdCommand(payload)
        command.execute()
        Thread.sleep(100) // wait for Dispatchers.IO coroutine to complete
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

    private fun setupLog() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any(), any()) } returns 0
        every { android.util.Log.e(any(), any(), any()) } returns 0
    }

    @Test
    fun `captures policy before command execution when uploads end disabled`() {
        assertQueuedEventPolicy(enabledAtExecution = false)
    }

    @Test
    fun `captures policy before command execution when uploads end enabled`() {
        assertQueuedEventPolicy(enabledAtExecution = true)
    }

    private fun assertQueuedEventPolicy(enabledAtExecution: Boolean) {
        mockkObject(NotiflyLogUtil)
        every { NotiflyLogUtil.logEventNonBlocking(any(), any(), any(), any(), any(), any()) } just Runs
        val previousState = NotiflySdkStateManager.getState()
        NotiflySdkStateManager.addSdkLifecycleListener(CommandDispatcher)
        try {
            NotiflySdkStateManager.setState(NotiflySdkState.NOT_INITIALIZED)
            Notifly.trackEvent(context, "A")
            Notifly.setEventLoggingEnabled(false)
            Notifly.trackEvent(context, "B")
            CommandDispatcher.dispatch(TrackEventCommand(TrackEventPayload(context, "in_app_message_show", isInternalEvent = true)))
            Notifly.setEventLoggingEnabled(true)
            Notifly.trackEvent(context, "C")
            Notifly.setEventLoggingEnabled(enabledAtExecution)

            verify(exactly = 0) { NotiflyLogUtil.logEventNonBlocking(any(), any(), any(), any(), any(), any()) }
            NotiflySdkStateManager.setState(NotiflySdkState.READY)
            verifySequence {
                NotiflyLogUtil.logEventNonBlocking(context, "A", emptyMap(), null, false, true)
                NotiflyLogUtil.logEventNonBlocking(context, "B", emptyMap(), null, false, false)
                NotiflyLogUtil.logEventNonBlocking(context, "in_app_message_show", emptyMap(), null, true, true)
                NotiflyLogUtil.logEventNonBlocking(context, "C", emptyMap(), null, false, true)
            }
        } finally {
            Notifly.setEventLoggingEnabled(true)
            NotiflySdkStateManager.removeSdkLifecycleListener(CommandDispatcher)
            NotiflySdkStateManager.setState(previousState)
            unmockkObject(NotiflyLogUtil)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `execute should call setState READY on success`() =
        runTest {
            // Given
            val payload = SetUserIdPayload(context, "newUserId")
            val command = SetUserIdCommand(payload)

            mockkObject(NotiflyUserUtil)
            coEvery { NotiflyUserUtil.setUserProperties(any(), any()) } returns Unit

            mockkObject(NotiflySdkStateManager)
            coEvery { NotiflySdkStateManager.setState(any()) } answers { callOriginal() }

            // When
            command.execute()

            // Then — use timeout to wait for Dispatchers.IO coroutine to complete
            verify(timeout = 5000, atLeast = 1) { NotiflySdkStateManager.setState(NotiflySdkState.READY) }
            verify(exactly = 0) { NotiflySdkStateManager.setState(NotiflySdkState.FAILED) }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `execute should call setState FAILED on failure`() =
        runTest {
            // Given
            val payload = SetUserIdPayload(context, "newUserId")
            val command = SetUserIdCommand(payload)

            mockkObject(NotiflyUserUtil)
            coEvery { NotiflyUserUtil.setUserProperties(any(), any()) } throws Exception()

            mockkObject(NotiflySdkStateManager)
            coEvery { NotiflySdkStateManager.setState(any()) } answers { callOriginal() }

            // When
            command.execute()

            // Then — use timeout to wait for Dispatchers.IO coroutine to complete
            verify(timeout = 5000, exactly = 1) { NotiflySdkStateManager.setState(NotiflySdkState.FAILED) }
        }
}
