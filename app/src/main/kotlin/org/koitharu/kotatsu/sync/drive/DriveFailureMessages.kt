package org.koitharu.kotatsu.sync.drive

import org.koitharu.kotatsu.R

internal val DriveFailureKind.title: Int get() = when (this) {
    DriveFailureKind.STORAGE_FULL -> R.string.drive_storage_full
    DriveFailureKind.RATE_LIMIT -> R.string.drive_throttle
    DriveFailureKind.PROJECT_LIMIT -> R.string.drive_project_limit
    DriveFailureKind.SIGN_IN -> R.string.drive_request_access
    DriveFailureKind.PERMISSION -> R.string.drive_permission
    DriveFailureKind.POLICY -> R.string.drive_org
    DriveFailureKind.SETUP -> R.string.drive_setup
    DriveFailureKind.REQUEST_TOO_LARGE -> R.string.drive_too_big
    DriveFailureKind.TEMPORARY -> R.string.drive_transient
    DriveFailureKind.LOCAL_LIMIT -> R.string.drive_file_limit
    DriveFailureKind.LOCAL_STORAGE -> R.string.drive_local_space
    DriveFailureKind.UNKNOWN -> R.string.drive_unknown
}
