package io.github.kniv001.apkworkbench

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.data.GoKeyStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class GoStorageTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun encryptedStorageSurvivesFreshInstancesAndReplacesOldRoutes() = runBlocking {
        val alias = "test-" + UUID.randomUUID()
        val vault = GoKeyStore(app, alias)
        val file = File(app.noBackupFilesDir, alias)
        val token = UUID.randomUUID().toString()
        val plain = GoModel("normal", false)
        val training = GoModel("training", true)
        try {
            val first = GoProvider(vault)
            first.save(token, true)
            first.select("p", plain)
            first.select("q", training)
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(token))
            val second = GoProvider(GoKeyStore(app, alias))
            second.restore()
            assertTrue(second.options.value.configured)
            assertEquals(mapOf("p" to plain, "q" to training), second.options.value.choices)
            assertEquals("training", second.reply("q", training).name)
            assertThrows(GoDenied::class.java) { second.reply("p", training) }
            second.save("", false)
            assertEquals(mapOf("p" to plain), vault.read()!!.choices)
            assertEquals(token, vault.read()!!.token)
            assertThrows(IllegalArgumentException::class.java) { second.select("q", training) }
            assertThrows(GoDenied::class.java) { second.reply("q", training) }
            second.save("replacement", false)
            assertTrue(second.options.value.choices.isEmpty())
            assertEquals("replacement", vault.read()!!.token)
            second.clear()
            assertFalse(second.options.value.configured)
            assertNull(vault.read())
            assertFalse(file.exists())
        } finally {
            vault.clear()
        }
    }

    @Test fun damagedCredentialCanBeReplacedWithoutPlaintextFallback() = runBlocking {
        val alias = "test-" + UUID.randomUUID()
        val vault = GoKeyStore(app, alias)
        try {
            val provider = GoProvider(vault)
            provider.save("before-damage", false)
            File(app.noBackupFilesDir, alias).writeBytes(ByteArray(30))
            provider.restore()
            assertTrue(provider.options.value.unavailable)
            assertFalse(provider.options.value.configured)
            provider.save("after-damage", false)
            assertFalse(provider.options.value.unavailable)
            assertEquals("after-damage", vault.read()!!.token)
        } finally {
            vault.clear()
        }
    }
}
