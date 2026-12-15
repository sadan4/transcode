@file:Suppress("FunctionName")

package zip.sadan.transcode.tray

import io.github.oshai.kotlinlogging.KotlinLogging
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.errors.PropertyReadOnly
import org.freedesktop.dbus.errors.UnknownInterface
import org.freedesktop.dbus.errors.UnknownProperty
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.atomic.AtomicInteger

private val logger = KotlinLogging.logger {}

/** What the tray icon shows. */
data class TrayContent(
    val tooltip: String,
    val windowShown: Boolean,
)

/**
 * A tray icon over D-Bus: a StatusNotifierItem with a com.canonical.dbusmenu menu, the protocol
 * Linux panels speak (Plasma, waybar, quickshell, GNOME's AppIndicator extension). AWT's tray
 * needs an XEmbed tray, which Wayland panels don't have.
 *
 * The icon re-registers when the panel restarts; [onHostChange] reports the panel coming and
 * going. Callbacks run on D-Bus threads.
 */
class SniTray private constructor(
    private val conn: DBusConnection,
    val busName: String,
    private val icons: List<Pixmap>,
    @Volatile private var content: TrayContent,
    private val onToggleWindow: () -> Unit,
    private val onQuit: () -> Unit,
    private val onHostChange: (present: Boolean) -> Unit,
) : AutoCloseable {
    private val revision = AtomicInteger(1)
    private var ownerHandler: AutoCloseable? = null

    fun update(next: TrayContent) {
        val prev = content
        if (next == prev) return
        content = next
        if (next.tooltip != prev.tooltip) send(StatusNotifierItem.NewToolTip(ITEM_PATH))
        if (next.windowShown != prev.windowShown) {
            send(DbusMenu.LayoutUpdated(MENU_PATH, UInt32(revision.incrementAndGet().toLong()), 0))
        }
    }

    private fun send(signal: org.freedesktop.dbus.messages.DBusSignal) {
        try {
            conn.sendMessage(signal)
        } catch (e: Exception) {
            logger.warn(e) { "tray: cannot send ${signal.name}" }
        }
    }

    private fun register(): Boolean =
        try {
            conn
                .getRemoteObject(WATCHER, WATCHER_PATH, StatusNotifierWatcher::class.java)
                .registerStatusNotifierItem(busName)
            true
        } catch (e: Exception) {
            logger.warn(e) { "tray: cannot register with $WATCHER" }
            false
        }

    private fun start(): Boolean {
        conn.exportObject(ITEM_PATH, Item())
        conn.exportObject(MENU_PATH, Menu())
        conn.requestBusName(busName)
        ownerHandler =
            conn.addSigHandler(DBus.NameOwnerChanged::class.java) { s ->
                if (s.name != WATCHER) return@addSigHandler
                if (s.newOwner.isEmpty()) {
                    logger.info { "tray: panel went away" }
                    onHostChange(false)
                } else {
                    logger.info { "tray: panel appeared; registering" }
                    onHostChange(register())
                }
            }
        return register()
    }

    override fun close() {
        quietly { ownerHandler?.close() }
        quietly { conn.releaseBusName(busName) }
        quietly { conn.close() }
    }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            logger.debug(e) { "tray: close" }
        }
    }

    private fun itemProperties(): Map<String, Variant<*>> {
        val c = content
        val noPixmaps = Variant(emptyList<Pixmap>(), "a${Pixmap.SIGNATURE}")
        return mapOf(
            "Category" to Variant("ApplicationStatus"),
            "Id" to Variant(ID),
            "Title" to Variant(TITLE),
            "Status" to Variant("Active"),
            "WindowId" to Variant(0),
            "IconName" to Variant(""),
            "IconPixmap" to Variant(icons, "a${Pixmap.SIGNATURE}"),
            "OverlayIconName" to Variant(""),
            "OverlayIconPixmap" to noPixmaps,
            "AttentionIconName" to Variant(""),
            "AttentionIconPixmap" to noPixmaps,
            "AttentionMovieName" to Variant(""),
            "ToolTip" to Variant(ToolTip("", emptyList(), TITLE, c.tooltip), ToolTip.SIGNATURE),
            "ItemIsMenu" to Variant(false),
            "Menu" to Variant(DBusPath(MENU_PATH)),
        )
    }

    private fun menuItems(): List<Pair<Int, Map<String, Variant<*>>>> =
        listOf(
            MENU_TOGGLE to
                mapOf("label" to Variant(if (content.windowShown) "Hide window" else "Show window")),
            MENU_SEPARATOR to mapOf("type" to Variant("separator")),
            MENU_QUIT to mapOf("label" to Variant("Quit")),
        )

    private fun menuRoot(): Map<String, Variant<*>> = mapOf("children-display" to Variant("submenu"))

    private fun menuProperties(id: Int): Map<String, Variant<*>>? =
        if (id == MENU_ROOT) menuRoot() else menuItems().firstOrNull { it.first == id }?.second

    private fun menuClicked(id: Int) {
        when (id) {
            MENU_TOGGLE -> onToggleWindow()
            MENU_QUIT -> onQuit()
        }
    }

    /** Shared plumbing for the exported objects' org.freedesktop.DBus.Properties. */
    abstract class ReadOnlyProperties(
        private val interfaceName: String,
    ) : Properties {
        abstract fun properties(): Map<String, Variant<*>>

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(
            iface: String,
            name: String,
        ): A {
            if (iface != interfaceName) throw UnknownInterface(iface)
            return (properties()[name] ?: throw UnknownProperty(name)) as A
        }

        override fun GetAll(iface: String): Map<String, Variant<*>> {
            if (iface != interfaceName) throw UnknownInterface(iface)
            return properties()
        }

        override fun <A : Any?> Set(
            iface: String,
            name: String,
            value: A,
        ): Unit = throw PropertyReadOnly(name)
    }

    inner class Item :
        ReadOnlyProperties(ITEM_INTERFACE),
        StatusNotifierItem {
        override fun properties() = itemProperties()

        override fun getObjectPath() = ITEM_PATH

        override fun activate(
            x: Int,
            y: Int,
        ) = onToggleWindow()

        override fun secondaryActivate(
            x: Int,
            y: Int,
        ) = Unit

        override fun contextMenu(
            x: Int,
            y: Int,
        ) = Unit

        override fun scroll(
            delta: Int,
            orientation: String,
        ) = Unit
    }

    inner class Menu :
        ReadOnlyProperties(MENU_INTERFACE),
        DbusMenu {
        override fun properties(): Map<String, Variant<*>> =
            mapOf(
                "Version" to Variant(UInt32(3)),
                "TextDirection" to Variant("ltr"),
                "Status" to Variant("normal"),
                "IconThemePath" to Variant(emptyList<String>(), "as"),
            )

        override fun getObjectPath() = MENU_PATH

        override fun getLayout(
            parentId: Int,
            recursionDepth: Int,
            propertyNames: List<String>,
        ): Tuple2<UInt32, MenuLayout> {
            val rev = UInt32(revision.get().toLong())
            if (parentId != MENU_ROOT) {
                val props = menuProperties(parentId) ?: throw UnknownProperty("menu item $parentId")
                return Tuple2(rev, MenuLayout(parentId, props, emptyList()))
            }
            val children =
                if (recursionDepth == 0) {
                    emptyList()
                } else {
                    menuItems().map { (id, props) ->
                        Variant(MenuLayout(id, props, emptyList()), MenuLayout.SIGNATURE)
                    }
                }
            return Tuple2(rev, MenuLayout(MENU_ROOT, menuRoot(), children))
        }

        override fun getGroupProperties(
            ids: List<Int>,
            propertyNames: List<String>,
        ): List<MenuItemProperties> = ids.mapNotNull { id -> menuProperties(id)?.let { MenuItemProperties(id, it) } }

        override fun getProperty(
            id: Int,
            name: String,
        ): Variant<*> = menuProperties(id)?.get(name) ?: throw UnknownProperty(name)

        override fun event(
            id: Int,
            eventId: String,
            data: Variant<*>,
            timestamp: UInt32,
        ) {
            if (eventId == "clicked") menuClicked(id)
        }

        override fun eventGroup(events: List<MenuEvent>): List<Int> {
            events.forEach { event(it.id, it.eventId, it.data, it.timestamp) }
            return events.map { it.id }.filter { menuProperties(it) == null }
        }

        override fun aboutToShow(id: Int) = false

        override fun aboutToShowGroup(ids: List<Int>): Tuple2<List<Int>, List<Int>> =
            Tuple2(emptyList(), ids.filter { menuProperties(it) == null })
    }

    companion object {
        const val WATCHER = "org.kde.StatusNotifierWatcher"
        private const val WATCHER_PATH = "/StatusNotifierWatcher"
        private const val ITEM_INTERFACE = "org.kde.StatusNotifierItem"
        private const val MENU_INTERFACE = "com.canonical.dbusmenu"
        const val ITEM_PATH = "/StatusNotifierItem"
        const val MENU_PATH = "/MenuBar"
        private const val ID = "transcode"
        private const val TITLE = "Transcode"
        private val instances = AtomicInteger()

        const val MENU_ROOT = 0
        const val MENU_TOGGLE = 1
        const val MENU_SEPARATOR = 2
        const val MENU_QUIT = 3

        /** Whether a panel showing StatusNotifierItems runs on the session bus [address] (null: the default one). */
        fun hostPresent(address: String? = null): Boolean =
            try {
                connect(address).use { conn ->
                    conn
                        .getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
                        .NameHasOwner(WATCHER)
                }
            } catch (e: Exception) {
                logger.debug(e) { "tray: no session bus" }
                false
            }

        /**
         * Publishes the icon on the session bus [address] (null: the default one). It shows once a
         * panel picks it up; [onHostChange] is not called for the initial registration, whose
         * result is [Opened.registered].
         */
        fun open(
            icons: List<Pixmap>,
            content: TrayContent,
            onToggleWindow: () -> Unit,
            onQuit: () -> Unit,
            onHostChange: (present: Boolean) -> Unit,
            address: String? = null,
        ): Opened {
            val conn = connect(address)
            val name = "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-${instances.incrementAndGet()}"
            val tray = SniTray(conn, name, icons, content, onToggleWindow, onQuit, onHostChange)
            try {
                return Opened(tray, tray.start())
            } catch (e: Exception) {
                tray.close()
                throw e
            }
        }

        private fun connect(address: String?): DBusConnection =
            (if (address == null) DBusConnectionBuilder.forSessionBus() else DBusConnectionBuilder.forAddress(address))
                .withShared(false)
                .build()
    }

    data class Opened(
        val tray: SniTray,
        val registered: Boolean,
    )
}
