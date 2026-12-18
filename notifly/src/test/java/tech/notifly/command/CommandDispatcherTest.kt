import android.content.Context
import android.content.SharedPreferences
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import tech.notifly.command.CommandDispatcher
import tech.notifly.command.models.SetUserIdCommand
import tech.notifly.command.models.SetUserIdPayload
import tech.notifly.command.models.SetUserPropertiesCommand
import tech.notifly.command.models.SetUserPropertiesPayload
import tech.notifly.sdk.NotiflySdkState
import tech.notifly.sdk.NotiflySdkStateManager
import tech.notifly.utils.N
import tech.notifly.utils.NotiflyUserUtil

class CommandDispatcherTest {
    private lateinit var context: Context

    @Before
    fun setup() {
        unmockkAll()
        context = mockk<Context>()
        setupSharedPreferences()
    }

    @After
    fun tearDown() {
        unmockkAll()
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `dispatch SetUserIdCommand should set state to REFRESHING before setUserProperties when SdkState is READY`() =
        runTest {
            // Given
            val payload = SetUserIdPayload(context, "newUserId")
            val command = SetUserIdCommand(payload)

            mockkObject(NotiflySdkStateManager)
            every { NotiflySdkStateManager.getState() } returns NotiflySdkState.READY
            coEvery { NotiflySdkStateManager.setState(any()) } answers { callOriginal() }

            mockkObject(NotiflyUserUtil)
            coEvery { NotiflyUserUtil.setUserProperties(any(), any()) } returns Unit

            // When
            CommandDispatcher.dispatch(command)

            // Then
            coVerifyOrder {
                NotiflySdkStateManager.setState(NotiflySdkState.REFRESHING)
                NotiflyUserUtil.setUserProperties(context, mapOf(N.KEY_EXTERNAL_USER_ID to "newUserId"))
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `queued commands after queued SetUserIdCommand should execute after user id refresh completes`() =
        runTest {
            // Given: SDK is refreshing, so both commands are queued in call order.
            val setUserIdCommand = SetUserIdCommand(SetUserIdPayload(context, "newUserId"))
            val userProperties = mapOf<String, Any?>("name" to "tester")
            val setUserPropertiesCommand = SetUserPropertiesCommand(SetUserPropertiesPayload(context, userProperties))

            mockkObject(NotiflyUserUtil)
            coEvery { NotiflyUserUtil.setUserProperties(any(), any()) } returns Unit

            NotiflySdkStateManager.removeSdkLifecycleListener(CommandDispatcher)
            NotiflySdkStateManager.addSdkLifecycleListener(CommandDispatcher)

            try {
                NotiflySdkStateManager.setState(NotiflySdkState.REFRESHING)

                // When
                CommandDispatcher.dispatch(setUserIdCommand)
                CommandDispatcher.dispatch(setUserPropertiesCommand)
                NotiflySdkStateManager.setState(NotiflySdkState.READY)

                // Then: wait until the queued setUserProperties command is drained, then
                // assert the identity update happens before app-supplied properties.
                coVerify(timeout = 5000) {
                    NotiflyUserUtil.setUserProperties(context, userProperties)
                }
                coVerifyOrder {
                    NotiflyUserUtil.setUserProperties(context, mapOf(N.KEY_EXTERNAL_USER_ID to "newUserId"))
                    NotiflyUserUtil.setUserProperties(context, userProperties)
                }
            } finally {
                NotiflySdkStateManager.removeSdkLifecycleListener(CommandDispatcher)
            }
        }
}
