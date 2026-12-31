package app.photonshare.protocol

enum class TransferState {
    IDLE,
    PAIRING,
    AWAITING_APPROVAL,
    TRANSFERRING,
    PAUSED,
    VERIFYING,
    COMPLETED,
    CANCELLED,
    FAILED
}

class InvalidStateTransitionException(
    val from: TransferState,
    val to: TransferState
) : IllegalStateException("Illegal state transition: $from -> $to")

class TransferStateMachine(initial: TransferState = TransferState.IDLE) {
    private val lock = Any()
    private var current: TransferState = initial
    private val listeners = mutableListOf<(TransferState, TransferState) -> Unit>()

    val state: TransferState
        get() = synchronized(lock) { current }

    fun canMoveTo(next: TransferState): Boolean = synchronized(lock) {
        canTransition(current, next)
    }

    fun transition(next: TransferState): TransferState = synchronized(lock) {
        if (next == current) return current
        if (!canTransition(current, next)) {
            throw InvalidStateTransitionException(current, next)
        }
        val prev = current
        current = next
        listeners.toList().forEach { it(next, prev) }
        next
    }

    fun addListener(listener: (TransferState, TransferState) -> Unit) = synchronized(lock) {
        listeners.add(listener)
    }

    fun removeListener(listener: (TransferState, TransferState) -> Unit) = synchronized(lock) {
        listeners.remove(listener)
    }

    companion object {
        private val legalTransitions: Map<TransferState, Set<TransferState>> = mapOf(
            TransferState.IDLE to setOf(
                TransferState.PAIRING,
                TransferState.AWAITING_APPROVAL,
                TransferState.TRANSFERRING,
                TransferState.CANCELLED,
                TransferState.FAILED
            ),
            TransferState.PAIRING to setOf(
                TransferState.AWAITING_APPROVAL,
                TransferState.CANCELLED,
                TransferState.FAILED
            ),
            TransferState.AWAITING_APPROVAL to setOf(
                TransferState.TRANSFERRING,
                TransferState.CANCELLED,
                TransferState.FAILED
            ),
            TransferState.TRANSFERRING to setOf(
                TransferState.PAUSED,
                TransferState.VERIFYING,
                TransferState.CANCELLED,
                TransferState.FAILED
            ),
            TransferState.PAUSED to setOf(
                TransferState.TRANSFERRING,
                TransferState.PAIRING,
                TransferState.CANCELLED,
                TransferState.FAILED
            ),
            TransferState.VERIFYING to setOf(
                TransferState.COMPLETED,
                TransferState.FAILED,
                TransferState.CANCELLED,
                TransferState.PAUSED
            ),
            TransferState.COMPLETED to setOf(TransferState.IDLE),
            TransferState.CANCELLED to setOf(TransferState.IDLE),
            TransferState.FAILED to setOf(
                TransferState.IDLE,
                TransferState.PAIRING,
                TransferState.TRANSFERRING
            )
        )

        fun canTransition(from: TransferState, to: TransferState): Boolean {
            return legalTransitions[from]?.contains(to) == true
        }
    }
}
