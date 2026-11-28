package org.trustweave.credential.didcomm.crypto.rotation

import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * Scheduled key rotation service.
 *
 * Automatically checks and rotates keys on a schedule.
 *
 * **Example Usage:**
 * ```kotlin
 * val rotationManager = KeyRotationManager(keyStore, kms, policy)
 * val scheduledRotation = ScheduledKeyRotation(
 *     rotationManager = rotationManager,
 *     interval = Duration.ofDays(1)
 * )
 *
 * scheduledRotation.start()
 * // ... later ...
 * scheduledRotation.close()
 * ```
 */
class ScheduledKeyRotation(
    private val rotationManager: KeyRotationManager,
    private val interval: Duration = Duration.ofDays(1),
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(ScheduledKeyRotation::class.java)
    private val rotationJob = AtomicReference<Job?>(null)
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /**
     * Starts scheduled rotation.
     */
    fun start() {
        val newJob =
            scope.launch(start = CoroutineStart.LAZY) {
                while (isActive) {
                    try {
                        rotationManager.checkAndRotate()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("Scheduled key rotation check failed", e)
                    }
                    delay(interval.toMillis())
                }
            }
        while (true) {
            val current = rotationJob.get()
            if (current != null && current.isActive) {
                newJob.cancel()
                return // Already started
            }
            if (rotationJob.compareAndSet(current, newJob)) {
                newJob.start()
                return
            }
        }
    }

    /**
     * Stops scheduled rotation.
     */
    fun stop() {
        rotationJob.getAndSet(null)?.cancel()
    }

    /**
     * Stops scheduled rotation and cancels the internal coroutine scope.
     */
    override fun close() {
        stop()
        scope.cancel()
    }

    /**
     * Checks if rotation is running.
     */
    fun isRunning(): Boolean = rotationJob.get()?.isActive == true
}
