package org.koitharu.kotatsu.sync.drive

import kotlinx.coroutines.asContextElement
import kotlinx.serialization.json.*
import okhttp3.Response
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

enum class DriveFailureKind {
    STORAGE_FULL, RATE_LIMIT, PROJECT_LIMIT, SIGN_IN, PERMISSION, POLICY, SETUP,
    REQUEST_TOO_LARGE, TEMPORARY, LOCAL_LIMIT, LOCAL_STORAGE, UNKNOWN
}

open class DriveApiException(
    val code: Int, message: String, val reason: String? = null,
    val retryAfter: Long? = null, val operation: String = "Drive",
) : IOException(message) {
    val kind: DriveFailureKind get() = when {
        reason == "storageQuotaExceeded" -> DriveFailureKind.STORAGE_FULL
        reason == "dailyLimitExceeded" -> DriveFailureKind.PROJECT_LIMIT
        reason in setOf("rateLimitExceeded", "userRateLimitExceeded", "RATE_LIMIT_EXCEEDED") || code == 429 -> DriveFailureKind.RATE_LIMIT
        reason in setOf("accessNotConfigured", "SERVICE_DISABLED") -> DriveFailureKind.SETUP
        reason == "domainPolicy" -> DriveFailureKind.POLICY
        code == 401 -> DriveFailureKind.SIGN_IN
        code == 403 && reason in setOf("insufficientPermissions", "insufficientFilePermissions", "forbidden") -> DriveFailureKind.PERMISSION
        code == 413 -> DriveFailureKind.REQUEST_TOO_LARGE
        code == 507 -> DriveFailureKind.STORAGE_FULL
        code == 408 || code in 500..599 -> DriveFailureKind.TEMPORARY
        else -> DriveFailureKind.UNKNOWN
    }

    companion object {
        fun parse(code: Int, body: String, retry: String?, operation: String): DriveApiException {
            val error = runCatching { Json.parseToJsonElement(body).jsonObject["error"] as? JsonObject }.getOrNull()
            val reason = sequenceOf("errors", "details").flatMap { key ->
                (error?.get(key) as? JsonArray).orEmpty().asSequence()
            }.mapNotNull { ((it as? JsonObject)?.get("reason") as? JsonPrimitive)?.content }
                .firstOrNull { it.matches(Regex("[A-Za-z0-9_]{1,80}")) }
            val now = System.currentTimeMillis()
            val retryAt = retry?.toLongOrNull()?.takeIf { it in 0..604800 }?.let { now + it * 1000 }
                ?: retry?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull() }
            return DriveApiException(code, "HTTP $code", reason, retryAt, operation)
        }
    }
}

internal fun Response.driveFailure(operation: String) =
    DriveApiException.parse(code, peekBody(16_384).string(), header("Retry-After"), operation)

internal fun DriveFailureKind.nextAttempt(attempt: Int, now: Long, retryAfter: Long?): Long {
    val delay = when (this) {
        DriveFailureKind.RATE_LIMIT, DriveFailureKind.TEMPORARY ->
            (30_000L shl attempt.coerceIn(0, 7)) + Random.nextLong(1000)
        DriveFailureKind.PROJECT_LIMIT -> 24 * 60 * 60_000L
        else -> return 0L
    }
    return maxOf(now + delay, retryAfter ?: 0L)
}

internal class DriveRunStats(var guard: () -> Unit = {}) {
    var requests = 0
    var downloaded = 0L
    var uploaded = 0L
    var cloudBytes = 0L
    var duplicates = 0
    var lastFailure: DriveApiException? = null
    var duplicatesInfo: String = ""
    fun context() = current.asContextElement(this)

    companion object { val current = ThreadLocal<DriveRunStats?>() }
}

class DriveSizeException(val section: String, val actualBytes: Long, val limitBytes: Long) :
    IOException("$section ($actualBytes / $limitBytes B)")
