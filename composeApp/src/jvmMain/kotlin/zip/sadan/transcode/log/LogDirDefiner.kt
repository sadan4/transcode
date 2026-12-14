package zip.sadan.transcode.log

import ch.qos.logback.core.PropertyDefinerBase
import zip.sadan.transcode.machine.AppPaths

/**
 * Gives `logback.xml` the log folder, so [zip.sadan.transcode.machine.AppPaths] stays the one place
 * paths are decided.
 */
class LogDirDefiner : PropertyDefinerBase() {
    override fun getPropertyValue(): String = AppPaths.logDir.toString()
}
