package io.github.jaggedjax.nikonremote.ptp

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Scheduling class of the operations a coroutine issues; lower [level] goes first. [PtpSession] lets a
 * waiting higher class overtake lower ones at the next operation boundary. Without one, operations are [INTERACTIVE].
 */
class PtpPriority private constructor(val level: Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PtpPriority> {
        /** Preview, capture, property changes and keep-alive. */
        val INTERACTIVE = PtpPriority(0)
        val THUMBNAIL = PtpPriority(1)
        val DOWNLOAD = PtpPriority(2)
        val LISTING = PtpPriority(3)
        internal const val LEVELS = 4

        internal suspend fun current(): Int = (coroutineContext[Key]?.level ?: 0).coerceIn(0, LEVELS - 1)
    }
}
