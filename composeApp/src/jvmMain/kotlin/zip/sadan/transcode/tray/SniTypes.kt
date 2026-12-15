@file:Suppress("FunctionName")

package zip.sadan.transcode.tray

import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

// D-Bus shapes for the StatusNotifierItem tray protocol
// (https://www.freedesktop.org/wiki/Specifications/StatusNotifierItem/) and the
// com.canonical.dbusmenu menu it points at. dbus-java maps these by reflection: struct fields are
// public and ordered by @Position, and signal classes are named after the signal.

@DBusInterfaceName("org.kde.StatusNotifierWatcher")
interface StatusNotifierWatcher : DBusInterface {
    @DBusMemberName("RegisterStatusNotifierItem")
    fun registerStatusNotifierItem(service: String)
}

@DBusInterfaceName("org.kde.StatusNotifierItem")
interface StatusNotifierItem : DBusInterface {
    @DBusMemberName("Activate")
    fun activate(
        x: Int,
        y: Int,
    )

    @DBusMemberName("SecondaryActivate")
    fun secondaryActivate(
        x: Int,
        y: Int,
    )

    @DBusMemberName("ContextMenu")
    fun contextMenu(
        x: Int,
        y: Int,
    )

    @DBusMemberName("Scroll")
    fun scroll(
        delta: Int,
        orientation: String,
    )

    class NewToolTip(
        path: String,
    ) : DBusSignal(path)
}

@DBusInterfaceName("com.canonical.dbusmenu")
interface DbusMenu : DBusInterface {
    @DBusMemberName("GetLayout")
    fun getLayout(
        parentId: Int,
        recursionDepth: Int,
        propertyNames: List<String>,
    ): Tuple2<UInt32, MenuLayout>

    @DBusMemberName("GetGroupProperties")
    fun getGroupProperties(
        ids: List<Int>,
        propertyNames: List<String>,
    ): List<MenuItemProperties>

    @DBusMemberName("GetProperty")
    fun getProperty(
        id: Int,
        name: String,
    ): Variant<*>

    @DBusMemberName("Event")
    fun event(
        id: Int,
        eventId: String,
        data: Variant<*>,
        timestamp: UInt32,
    )

    @DBusMemberName("EventGroup")
    fun eventGroup(events: List<MenuEvent>): List<Int>

    @DBusMemberName("AboutToShow")
    fun aboutToShow(id: Int): Boolean

    @DBusMemberName("AboutToShowGroup")
    fun aboutToShowGroup(ids: List<Int>): Tuple2<List<Int>, List<Int>>

    class LayoutUpdated(
        path: String,
        @JvmField val revision: UInt32,
        @JvmField val parent: Int,
    ) : DBusSignal(path, revision, parent)
}

/** `(iiay)`: one icon size as ARGB32 pixels in network byte order. */
@JvmSuppressWildcards
class Pixmap(
    @field:Position(0) @JvmField val width: Int,
    @field:Position(1) @JvmField val height: Int,
    @field:Position(2) @JvmField val argb: ByteArray,
) : Struct() {
    companion object {
        const val SIGNATURE = "(iiay)"
    }
}

/** `(sa(iiay)ss)` */
@JvmSuppressWildcards
class ToolTip(
    @field:Position(0) @JvmField val iconName: String,
    @field:Position(1) @JvmField val iconPixmap: List<Pixmap>,
    @field:Position(2) @JvmField val title: String,
    @field:Position(3) @JvmField val description: String,
) : Struct() {
    companion object {
        const val SIGNATURE = "(sa(iiay)ss)"
    }
}

/** `(ia{sv}av)`: a menu item, its properties and its children (each a variant of this struct). */
@JvmSuppressWildcards
class MenuLayout(
    @field:Position(0) @JvmField val id: Int,
    @field:Position(1) @JvmField val properties: Map<String, Variant<*>>,
    @field:Position(2) @JvmField val children: List<Variant<*>>,
) : Struct() {
    companion object {
        const val SIGNATURE = "(ia{sv}av)"
    }
}

/** `(ia{sv})` */
@JvmSuppressWildcards
class MenuItemProperties(
    @field:Position(0) @JvmField val id: Int,
    @field:Position(1) @JvmField val properties: Map<String, Variant<*>>,
) : Struct()

/** `(isvu)` */
@JvmSuppressWildcards
class MenuEvent(
    @field:Position(0) @JvmField val id: Int,
    @field:Position(1) @JvmField val eventId: String,
    @field:Position(2) @JvmField val data: Variant<*>,
    @field:Position(3) @JvmField val timestamp: UInt32,
) : Struct()

/**
 * Several out arguments. dbus-java takes their D-Bus types from the method's declared type
 * arguments, so a tuple has to be generic.
 */
class Tuple2<A, B>(
    @field:Position(0) @JvmField val first: A,
    @field:Position(1) @JvmField val second: B,
) : Tuple()
