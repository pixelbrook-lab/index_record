package com.melonhu.indexrecord.nas

import java.io.IOException

/** Keep server status separate from display text and free-form origin error bodies. */
internal class NasHttpFailure(val code: Int, message: String = "NAS HTTP $code") : IOException(message)

internal fun isNasClientError(error: Throwable): Boolean = when (error) {
    is NasArchiveHoldException -> true
    is NasHttpFailure -> when (error.code) {
        400, 401, 403, 404, 409, 413, 422 -> true
        else -> false
    }
    else -> false
}
