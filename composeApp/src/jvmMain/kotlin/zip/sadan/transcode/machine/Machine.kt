package zip.sadan.transcode.machine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface Machine {
    val id: String

    @Serializable
    @SerialName("local")
    data object Local : Machine {
        override val id
            get() = "local"
    }

    @Serializable
    @SerialName("remote")
    data class Remote(val alias: String) : Machine {
        override val id
            get() = "ssh:$alias"
    }
}

@Serializable data class Location(val machine: Machine, val path: String)
