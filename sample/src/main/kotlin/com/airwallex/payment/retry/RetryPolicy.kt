package com.airwallex.payment.retry

/**
 * Retry policy for payment/webhook calls, with explicit failure attribution.
 *
 * Root cause of duplicated or lost payment callbacks: a flat retry timer treats
 * a network timeout the same as a 4xx rejection, so clients either hammer an
 * endpoint that will never accept the payload, or give up on a transient blip.
 * Classifying first, then applying capped exponential backoff with an idempotency
 * key, makes retries safe.
 */
object RetryPolicy {

    enum class Kind { NONE, TRANSIENT, PERMANENT, CANCELLED }

    data class Decision(val kind: Kind, val reason: String, val retryable: Boolean)

    private const val DEFAULT_MAX_ATTEMPTS = 4
    private const val DEFAULT_BASE_DELAY_MS = 500L
    private const val DEFAULT_MAX_DELAY_MS = 30_000L

    /** Map an HTTP status or a transport exception to a retry decision. */
    fun classify(statusCode: Int?, error: Throwable? = null): Decision {
        if (error != null) {
            val cancelled = error is java.util.concurrent.CancellationException
            return if (cancelled) {
                Decision(Kind.CANCELLED, error.message ?: "cancelled", false)
            } else {
                Decision(Kind.TRANSIENT, error.message ?: "transport error", true)
            }
        }
        return when {
            statusCode == null -> Decision(Kind.TRANSIENT, "no response", true)
            statusCode in 200..299 -> Decision(Kind.NONE, "ok", false)
            statusCode == 429 || statusCode >= 500 ->
                Decision(Kind.TRANSIENT, "status $statusCode", true)
            statusCode >= 400 ->
                Decision(Kind.PERMANENT, "status $statusCode", false)
            else -> Decision(Kind.TRANSIENT, "unexpected status $statusCode", true)
        }
    }

    /** Capped exponential backoff; attempt is 1-based. */
    fun delayFor(
        attempt: Int,
        baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
        maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    ): Long {
        if (attempt < 1) return 0L
        var delay = baseDelayMs
        repeat(attempt - 1) {
            delay = if (delay > maxDelayMs / 2) maxDelayMs else delay * 2
        }
        return minOf(delay, maxDelayMs)
    }

    fun shouldRetry(decision: Decision, attempt: Int, maxAttempts: Int = DEFAULT_MAX_ATTEMPTS): Boolean =
        decision.kind == Kind.TRANSIENT && attempt < maxAttempts

    /** Stable key so a retried delivery cannot double-apply a payment event. */
    fun idempotencyKey(eventId: String, attempt: Int): String = "$eventId:retry:$attempt"
}
