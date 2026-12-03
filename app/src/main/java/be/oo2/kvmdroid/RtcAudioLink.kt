package be.oo2.kvmdroid

/** Audio lifecycle for one WebRTC attempt, independent of video and signaling health. */
class RtcAudioLink {
    enum class PeerState { CONNECTED, DISCONNECTED, ENDED }
    enum class Action { ACTIVATE, WAIT_FOR_RECOVERY, RECONNECT, FALL_BACK }

    var hasConnected = false
        private set
    private var connected = false
    private var ended = false

    fun onState(state: PeerState): Action? {
        if (ended) return null
        return when (state) {
            PeerState.CONNECTED -> if (connected) null else {
                hasConnected = true
                connected = true
                Action.ACTIVATE
            }
            PeerState.DISCONNECTED -> if (!connected) null else {
                connected = false
                Action.WAIT_FOR_RECOVERY
            }
            PeerState.ENDED -> end()
        }
    }

    fun onTimeout(): Action? = if (connected || ended) null else end()

    private fun end(): Action {
        ended = true
        return if (hasConnected) Action.RECONNECT else Action.FALL_BACK
    }
}
