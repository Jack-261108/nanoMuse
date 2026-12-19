package io.github.nanomuse.hands

/** Whether the screen can be read and acted on this step. */
internal enum class HandsScreenState {
    WAITING_FOR_FRAME, PROTECTED, READY;

    companion object {
        fun classify(hasFrame: Boolean, black: Boolean): HandsScreenState = when {
            !hasFrame -> WAITING_FOR_FRAME
            black -> PROTECTED
            else -> READY
        }
    }
}
