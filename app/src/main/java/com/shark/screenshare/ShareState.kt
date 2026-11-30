package com.shark.screenshare

data class ShareState(
    val running: Boolean = false,
    /** Same Wi-Fi link, e.g. http://192.168.0.5:8080 */
    val lanUrl: String? = null,
    /** Internet link on the relay server, e.g. https://x.onrender.com/view/AB12CD */
    val publicUrl: String? = null,
    /** Full link to share (PIN included, as a path or #pin hash). */
    val shareUrl: String? = null,
    val pin: String? = null,
    val relayStatus: RelayClient.Status? = null,
    val viewers: Int = 0,
    val controlEnabled: Boolean = false,
    val audioOn: Boolean = false,
)
