package zip.sadan.transcode.tray

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.isExecutable
import kotlin.time.Duration.Companion.seconds

private fun onPath(cmd: String) =
    System
        .getenv("PATH")
        .orEmpty()
        .split(':')
        .any { it.isNotEmpty() && Path(it, cmd).isExecutable() }

class FakeWatcher : StatusNotifierWatcher {
    val registered = CopyOnWriteArrayList<String>()

    override fun registerStatusNotifierItem(service: String) {
        registered += service
    }

    override fun getObjectPath() = "/StatusNotifierWatcher"
}

/**
 * Runs the tray against a private dbus-daemon with a stand-in panel, and reads it back with
 * busctl so the wire format is checked by an independent D-Bus implementation.
 */
class SniTraySpec :
    FunSpec({
        test("pixmap is ARGB32 big-endian") {
            val image = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB)
            image.setRGB(0, 0, 0x80336699.toInt())
            val p = pixmap(image)
            p.width shouldBe 3
            p.height shouldBe 2
            p.argb.size shouldBe 3 * 2 * 4
            ByteBuffer.wrap(p.argb).int shouldBe 0x80336699.toInt()
        }

        val enabled = onPath("dbus-daemon") && onPath("busctl")
        val cleanup = mutableListOf<() -> Unit>()
        afterSpec { cleanup.forEach { runCatching(it) } }
        context("on a private bus").config(enabledIf = { enabled }) {
            val daemon by lazy {
                ProcessBuilder("dbus-daemon", "--session", "--nofork", "--print-address").start()
            }
            val address by lazy { daemon.inputStream.bufferedReader().readLine() }
            val panel by lazy { DBusConnectionBuilder.forAddress(address).withShared(false).build() }
            var opened: SniTray.Opened? = null
            val watcher = FakeWatcher()
            val toggles = CopyOnWriteArrayList<Unit>()
            val quits = CopyOnWriteArrayList<Unit>()
            val hostChanges = CopyOnWriteArrayList<Boolean>()

            cleanup += { opened?.tray?.close() }
            cleanup += { panel.close() }
            cleanup += { daemon.destroy() }

            fun tray() = opened!!.tray

            fun busctl(vararg args: String): JsonElement {
                val p =
                    ProcessBuilder(listOf("busctl", "--address=$address", "--json=short", "--") + args)
                        .redirectErrorStream(true)
                        .start()
                val out = p.inputStream.bufferedReader().readText()
                p.waitFor(10, TimeUnit.SECONDS)
                check(p.exitValue() == 0) { "busctl ${args.toList()}: $out" }
                return if (out.isBlank()) JsonNull else Json.parseToJsonElement(out)
            }

            fun itemProperty(name: String) =
                busctl("get-property", tray().busName, SniTray.ITEM_PATH, "org.kde.StatusNotifierItem", name)
                    .jsonObject["data"]!!

            fun menuLabels(): List<String> {
                val reply =
                    busctl("call", tray().busName, SniTray.MENU_PATH, "com.canonical.dbusmenu", "GetLayout", "iias", "0", "-1", "0")
                val layout = reply.jsonObject["data"]!!.jsonArray[1].jsonArray
                return layout[2].jsonArray.map { child ->
                    val props = child.jsonObject["data"]!!.jsonArray[1].jsonObject
                    (props["label"] ?: props["type"])!!.jsonObject["data"]!!.jsonPrimitive.content
                }
            }

            test("hostPresent is false without a panel") {
                SniTray.hostPresent(address) shouldBe false
            }

            test("registers with the panel") {
                panel.exportObject("/StatusNotifierWatcher", watcher)
                panel.requestBusName(SniTray.WATCHER)
                SniTray.hostPresent(address) shouldBe true
                val o =
                    SniTray.open(
                        icons = listOf(Pixmap(1, 1, byteArrayOf(-1, 0x33, 0x66, -103))),
                        content = TrayContent("Idle", windowShown = true),
                        onToggleWindow = { toggles += Unit },
                        onQuit = { quits += Unit },
                        onHostChange = { hostChanges += it },
                        address = address,
                    )
                opened = o
                o.registered shouldBe true
                watcher.registered shouldContainExactly listOf(o.tray.busName)
            }

            test("exposes the item properties") {
                itemProperty("Title").jsonPrimitive.content shouldBe "Transcode"
                itemProperty("Status").jsonPrimitive.content shouldBe "Active"
                itemProperty("Menu").jsonPrimitive.content shouldBe SniTray.MENU_PATH
                val pixmaps = itemProperty("IconPixmap").jsonArray
                pixmaps.size shouldBe 1
                pixmaps[0].jsonArray.let {
                    it[0].jsonPrimitive.int shouldBe 1
                    it[2].jsonArray.map { b -> b.jsonPrimitive.int } shouldBe listOf(255, 0x33, 0x66, 153)
                }
                itemProperty("ToolTip").jsonArray[3].jsonPrimitive.content shouldBe "Idle"
                val all =
                    busctl(
                        "call",
                        tray().busName,
                        SniTray.ITEM_PATH,
                        "org.freedesktop.DBus.Properties",
                        "GetAll",
                        "s",
                        "org.kde.StatusNotifierItem",
                    )
                (all.jsonObject["data"]!!.jsonArray[0] as JsonObject).keys.contains("IconPixmap") shouldBe true
            }

            test("Activate toggles the window") {
                busctl("call", tray().busName, SniTray.ITEM_PATH, "org.kde.StatusNotifierItem", "Activate", "ii", "0", "0")
                toggles.size shouldBe 1
            }

            test("menu layout and clicks") {
                menuLabels() shouldBe listOf("Hide window", "separator", "Quit")
                busctl(
                    "call",
                    tray().busName,
                    SniTray.MENU_PATH,
                    "com.canonical.dbusmenu",
                    "Event",
                    "isvu",
                    SniTray.MENU_QUIT.toString(),
                    "clicked",
                    "s",
                    "",
                    "0",
                )
                quits.size shouldBe 1
                busctl(
                    "call",
                    tray().busName,
                    SniTray.MENU_PATH,
                    "com.canonical.dbusmenu",
                    "EventGroup",
                    "a(isvu)",
                    "1",
                    SniTray.MENU_TOGGLE.toString(),
                    "clicked",
                    "s",
                    "",
                    "0",
                )
                toggles.size shouldBe 2
                val aboutToShow =
                    busctl(
                        "call",
                        tray().busName,
                        SniTray.MENU_PATH,
                        "com.canonical.dbusmenu",
                        "AboutToShowGroup",
                        "ai",
                        "2",
                        "1",
                        "9",
                    )
                aboutToShow.jsonObject["data"]!!.jsonArray.map { a -> a.jsonArray.map { it.jsonPrimitive.int } } shouldBe
                    listOf(emptyList(), listOf(9))
                val version = busctl("get-property", tray().busName, SniTray.MENU_PATH, "com.canonical.dbusmenu", "Version")
                version.jsonObject["data"]!!.jsonPrimitive.int shouldBe 3
            }

            test("update changes the menu and tooltip and signals the panel") {
                val layoutUpdates = CopyOnWriteArrayList<Long>()
                val tooltips = CopyOnWriteArrayList<Unit>()
                panel.addSigHandler(DbusMenu.LayoutUpdated::class.java) { layoutUpdates += it.revision.toLong() }
                panel.addSigHandler(StatusNotifierItem.NewToolTip::class.java) { tooltips += Unit }
                tray().update(TrayContent("1 job running", windowShown = false))
                eventually(5.seconds) {
                    layoutUpdates.size shouldBe 1
                    tooltips.size shouldBe 1
                }
                menuLabels().first() shouldBe "Show window"
                itemProperty("ToolTip").jsonArray[3].jsonPrimitive.content shouldBe "1 job running"
            }

            test("re-registers when the panel restarts") {
                panel.releaseBusName(SniTray.WATCHER)
                eventually(5.seconds) { hostChanges shouldContainExactly listOf(false) }
                panel.requestBusName(SniTray.WATCHER)
                eventually(5.seconds) { hostChanges shouldContainExactly listOf(false, true) }
                watcher.registered shouldContainExactly listOf(tray().busName, tray().busName)
            }

            test("close drops the item from the bus") {
                val name = tray().busName
                tray().close()
                val names = busctl("call", "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "ListNames")
                (names.jsonObject["data"]!!.jsonArray[0] as JsonArray).map { it.jsonPrimitive.content }.contains(name) shouldBe false
            }
        }
    })
