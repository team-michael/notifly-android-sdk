package tech.notifly

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verifySequence
import org.junit.After
import org.junit.Before
import org.junit.Test
import tech.notifly.storage.NotiflyStorage
import tech.notifly.storage.NotiflyStorageItem

class NotiflyInitializationTest {
    private val context = mockk<Context>()
    private val projectId = "0123456789abcdef0123456789abcdef"
    private val username = "test-username"

    @Before
    fun setup() {
        mockkObject(Notifly, NotiflyStorage)
        every { NotiflyStorage.put(context, any<NotiflyStorageItem<String?>>(), any()) } returns Unit
        every { Notifly.initializeWithContext(context) } returns true
    }

    @After
    fun cleanup() {
        unmockkObject(Notifly, NotiflyStorage)
    }

    @Test
    fun `initialize stores the username as the compatibility value`() {
        Notifly.initialize(context, projectId, username)

        verifyMetadataAndBootstrap()
    }

    @Test
    @Suppress("DEPRECATION")
    fun `initialize ignores the legacy password`() {
        Notifly.initialize(context, projectId, username, password = "test-legacy-password")

        verifyMetadataAndBootstrap()
    }

    private fun verifyMetadataAndBootstrap() {
        verifySequence {
            NotiflyStorage.put(context, NotiflyStorageItem.PROJECT_ID, projectId)
            NotiflyStorage.put(context, NotiflyStorageItem.USERNAME, username)
            NotiflyStorage.put(context, NotiflyStorageItem.PASSWORD, username)
            Notifly.initializeWithContext(context)
        }
    }
}
