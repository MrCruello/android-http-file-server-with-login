package fileserver.app

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import fileserver.ClientLimit
import fileserver.Passwords
import fileserver.User
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val app: Application get() = RuntimeEnvironment.getApplication()
private val store get() = SettingsStore.get(app)
private fun alice(root: String = "/sdcard") = User("alice", Passwords.hash("secret"), root)
private fun freePort() = ServerSocket(0).use { it.localPort }

private fun reset() {
    SettingsStore.reloadForTest()
}

private fun waitFor(what: String, test: () -> Boolean) {
    repeat(200) {
        shadowOf(Looper.getMainLooper()).idle()
        if (test()) return
        Thread.sleep(50)
    }
    error("Timed out: $what (${ServerService.state.value})")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class BackgroundTest {
    @Before
    fun before() = reset()

    private fun broadcast(action: String): Intent? {
        BootReceiver().onReceive(app, Intent(action))
        return shadowOf(app).nextStartedService
    }

    @Test
    fun `boot starts the server only when switched on and set up`() {
        assertNull(broadcast(Intent.ACTION_BOOT_COMPLETED), "no users yet")
        store.update { it.copy(users = listOf(alice())) }
        assertEquals(ServerService::class.java.name, broadcast(Intent.ACTION_BOOT_COMPLETED)?.component?.className)
        assertNotNull(broadcast(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(broadcast("something.else"))
        store.update { it.copy(startAtBoot = false) }
        assertNull(broadcast(Intent.ACTION_BOOT_COMPLETED))
    }

    @Test
    fun `the manifest registers the receiver for boot`() {
        val receivers = app.packageManager.queryBroadcastReceivers(Intent(Intent.ACTION_BOOT_COMPLETED), 0)
        assertTrue(receivers.any { it.activityInfo.name == BootReceiver::class.java.name })
    }

    @Test
    fun `settings survive a restart`() {
        val users = listOf(alice(), User("böb \"x\"", "h", "/storage/ab cd/é"))
        for (limit in listOf(ClientLimit.ThisDevice, ClientLimit.Proxy("192.168.1.5"), ClientLimit.None)) {
            store.update { Settings(9001, false, users, limit) }
            SettingsStore.reloadForTest()
            assertEquals(Settings(9001, false, users, limit), store.settings.value)
        }
        // As saved by version 1.0.
        app.getSharedPreferences("settings", 0).edit().remove("limit").commit()
        SettingsStore.reloadForTest()
        assertEquals(Settings(9001, false, users), store.settings.value)
    }

    @Test
    fun `service serves files, follows changes, reports a taken port and stops`() {
        val home = Files.createTempDirectory("home").toFile()
        File(home, "hello.txt").writeText("hi")
        val first = freePort()
        store.update { it.copy(port = first, users = listOf(alice(home.path))) }
        val service = Robolectric.buildService(ServerService::class.java).create().startCommand(0, 1)
        waitFor("start") { ServerService.state.value == ServerState.Running(first) }
        assertNotNull(shadowOf(service.get()).lastForegroundNotification)
        assertEquals("hi", get(first))

        val second = freePort()
        store.update { it.copy(port = second) }
        service.startCommand(0, 2)
        waitFor("new port") { ServerService.state.value == ServerState.Running(second) }
        assertEquals("hi", get(second))
        assertNull(get(first))

        for (limit in listOf(ClientLimit.Proxy("192.0.2.77"), ClientLimit.ThisDevice)) {
            store.update { it.copy(limit = limit) }
            service.startCommand(0, 3)
            waitFor("$limit") { ServerService.state.value == ServerState.Running(second, limit) }
            assertEquals(if (limit == ClientLimit.ThisDevice) "hi" else "403", get(second))
        }

        store.update { it.copy(users = listOf(alice(home.path).copy(name = "other"))) }
        service.startCommand(0, 3)
        waitFor("alice removed") { get(second) == "401" }

        ServerSocket(0).use { taken ->
            store.update { it.copy(port = taken.localPort) }
            service.startCommand(0, 4)
            waitFor("failure") { ServerService.state.value is ServerState.Failed }
            assertTrue("used by another app" in assertIs<ServerState.Failed>(ServerService.state.value).message)
        }
        service.destroy()
        waitFor("stop") { ServerService.state.value == ServerState.Stopped }
        assertNull(get(second))
    }

    private fun get(port: Int): String? = try {
        val c = URI("http://127.0.0.1:$port/dav/hello.txt").toURL().openConnection() as HttpURLConnection
        c.setRequestProperty("Authorization", "Basic YWxpY2U6c2VjcmV0")
        if (c.responseCode == 200) c.inputStream.readBytes().decodeToString() else c.responseCode.toString()
    } catch (_: java.net.ConnectException) {
        null
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Android 10: Robolectric has no storage volumes, which the Android 11+ permission check needs.
@Config(sdk = [29], qualifiers = "w400dp-h850dp-xhdpi")
class ScreenTest {
    init {
        reset()
        store.update { it.copy(users = listOf(alice("/storage/emulated/0/Alice"))) }
    }

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    @After
    fun after() = reset()

    private fun settle() = rule.mainClock.advanceTimeBy(500)

    @Test
    fun `port and boot switch are saved`() {
        // The blinking text cursor would keep the test waiting for the screen to settle forever.
        rule.mainClock.autoAdvance = false
        settle()
        rule.onNodeWithText("Start").assertIsEnabled()
        screenshot("main")

        val port = rule.onNode(hasSetTextAction() and hasText("Port"))
        port.performTextReplacement("80")
        settle()
        rule.onNodeWithText("Apply").assertIsNotEnabled()
        port.performTextReplacement("9090")
        settle()
        rule.onNodeWithText("Apply").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertEquals(9090, store.settings.value.port)
        rule.onNodeWithText("Start when the device starts").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertEquals(false, store.settings.value.startAtBoot)

        rule.onNodeWithText("Only a reverse proxy").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        val address = rule.onNode(hasSetTextAction() and hasText("Proxy address"))
        address.performTextReplacement("192.168.1")
        settle()
        // The port's button comes first.
        rule.onAllNodesWithText("Apply")[1].assertIsNotEnabled()
        address.performTextReplacement("192.168.1.5")
        settle()
        assertEquals(ClientLimit.None, store.settings.value.limit, "nothing changes before Apply")
        screenshot("proxy")
        rule.onAllNodesWithText("Apply")[1].performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertEquals(ClientLimit.Proxy("192.168.1.5"), store.settings.value.limit)
        rule.onNodeWithText("Only this device").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        rule.onAllNodesWithText("Apply")[1].performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertEquals(ClientLimit.ThisDevice, store.settings.value.limit)
    }

    private fun screenshot(name: String) {
        val dir = File("build/screenshots").apply { mkdirs() }
        val view = rule.activity.window.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { view.draw(Canvas(image)) }
        File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
