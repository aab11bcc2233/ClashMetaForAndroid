package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class UiConfiguration(
    @SerialName("mixed-port")
    var mixedPort: Int = 0,

    @SerialName("socks-port")
    var socksPort: Int = 0,

    @SerialName("port")
    var httpPort: Int = 0,

    @SerialName("allow-lan")
    var allowLan: Boolean = false,

    @SerialName("has-authentication")
    var hasAuthentication: Boolean = false,

    // Non-null when the mixed listener failed to start (Concord
    // engine.state faults); the LAN card must not claim sharing is on.
    @SerialName("listener-fault")
    var listenerFault: String? = null,
) : Parcelable {
    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<UiConfiguration> {
        override fun createFromParcel(parcel: Parcel): UiConfiguration {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<UiConfiguration?> {
            return arrayOfNulls(size)
        }
    }
}
