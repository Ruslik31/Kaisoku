package org.koitharu.kotatsu.sync.drive

import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.backups.domain.BackupSection
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import javax.inject.Provider
import org.koitharu.kotatsu.core.db.MangaDatabase
import org.koitharu.kotatsu.core.util.ext.processLifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

enum class SyncBackend {
	NONE,
	KAISOKU_SERVER,
	GOOGLE_DRIVE,
}

enum class DriveContentSection(val backupSections: Set<BackupSection>) {
	LIBRARY(setOf(BackupSection.CATEGORIES, BackupSection.FAVOURITES, BackupSection.FAVORITE_ORDER)),
	HISTORY(setOf(BackupSection.HISTORY)),
	BOOKMARKS(setOf(BackupSection.BOOKMARKS)),
	TRACKING(setOf(BackupSection.TRACKS, BackupSection.SCROBBLING)),
	SETTINGS(
		setOf(
			BackupSection.SETTINGS,
			BackupSection.SETTINGS_READER_GRID,
			BackupSection.SOURCES,
			BackupSection.SAVED_FILTERS,
			BackupSection.MANGA_PREFERENCES,
		),
	),
	STATISTICS(setOf(BackupSection.STATS)),
}

@Singleton
class SyncBackendSettings @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: Provider<MangaDatabase>,
) {

	private val recordingLock = Any()
    private val options = context.getSharedPreferences("google_drive_options", Context.MODE_PRIVATE)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (!options.contains("migrated")) options.edit {
            if (prefs.contains(KEY_INTERVAL)) putInt(KEY_INTERVAL, prefs.getInt(KEY_INTERVAL, 360))
            if (prefs.contains(KEY_WIFI_ONLY)) putBoolean(KEY_WIFI_ONLY, prefs.getBoolean(KEY_WIFI_ONLY, false))
            if (prefs.contains(KEY_SYNC_ON_START)) putBoolean(KEY_SYNC_ON_START, prefs.getBoolean(KEY_SYNC_ON_START, true))
            prefs.getStringSet(KEY_CONTENT_SECTIONS, null)?.let { putStringSet(KEY_CONTENT_SECTIONS, it) }
            putBoolean("migrated", true)
        }
    }

    val generation: String get() = prefs.getString("generation", "legacy") ?: "legacy"
    val permissionId: String? get() = prefs.getString("permission", null)
    val journalAccount: String get() = checkNotNull(prefs.getString("journal_account", null))
    val retryAt: Long get() = prefs.getLong("retry_at", 0)
    val failures: Int get() = prefs.getInt("failures", 0)
    val blocked: Boolean get() = prefs.getBoolean("blocked", false)
    val diagnostic: String get() = prefs.getString("report", "").orEmpty()
    val waitingReason: String? get() = prefs.getString("waiting", null)
    var pendingReason: String?
        get() = prefs.getString("queue_reason", null)
        set(value) = prefs.edit { putString("queue_reason", value) }

    @Synchronized fun invalidate() = prefs.edit(commit = true) {
        putString("generation", UUID.randomUUID().toString())
        remove("retry_at"); remove("failures"); remove("blocked"); remove("waiting"); remove("queue_reason")
    }

    @Synchronized fun connect(user: GoogleDriveApi.DriveUser) {
        require(user.permissionId.isNotBlank())
        val same = permissionId == user.permissionId
        val migrated = permissionId == null && accountEmail != null && accountEmail.equals(user.emailAddress, true)
        val journal = if (same) journalAccount else if (migrated) checkNotNull(accountEmail).lowercase()
            else "drive/" + user.permissionId
        invalidate()
        prefs.edit(commit = true) {
            putString("permission", user.permissionId); putString("journal_account", journal)
            putString(KEY_ACCOUNT_EMAIL, user.emailAddress); putString(KEY_ACCOUNT_NAME, user.displayName)
            remove(KEY_LAST_ERROR)
            if (!same && !migrated) { remove(KEY_LAST_SYNC); remove("report") }
            remove("upload_session"); remove("upload_path")
        }
    }

    @Synchronized fun acceptLegacy(user: GoogleDriveApi.DriveUser, expected: String): Boolean {
        if (generation != expected || backend != SyncBackend.GOOGLE_DRIVE) return false
        if (permissionId != null) return permissionId == user.permissionId
        val email = accountEmail ?: return false
        if (!email.equals(user.emailAddress, true) || user.permissionId.isBlank()) return false
        prefs.edit(commit = true) { putString("permission", user.permissionId); putString("journal_account", email.lowercase()) }
        return true
    }

    @Synchronized fun forgetAccount() {
        invalidate()
        prefs.edit(commit = true) {
            for (key in listOf("permission", "journal_account", KEY_ACCOUNT_EMAIL, KEY_ACCOUNT_NAME,
                KEY_LAST_ERROR, KEY_LAST_SYNC, "report")) remove(key)
        }
    }

    @Synchronized fun record(expected: String, message: String?, report: String, next: Long = 0,
        pause: Boolean = false, success: Boolean = false) {
        if (generation != expected) return
        prefs.edit {
            putString(KEY_LAST_ERROR, message); putString("report", report)
            putLong("retry_at", next); putBoolean("blocked", pause)
            putInt("failures", if (message == null) 0 else failures + 1)
            remove("queue_reason")
            if (success) putLong(KEY_LAST_SYNC, System.currentTimeMillis())
        }
    }


	var backend: SyncBackend
		get() = prefs.getString(KEY_BACKEND, null)?.let { runCatching { SyncBackend.valueOf(it) }.getOrNull() }
			?: migrateBackend()
		set(value) {
            if (prefs.getString(KEY_BACKEND, null) != value.name) {
                invalidate()
                prefs.edit(commit = true) { putString(KEY_BACKEND, value.name) }
            }
            processLifecycleScope.launch(Dispatchers.IO) {
                val db = database.get().openHelper.writableDatabase
                synchronized(recordingLock) {
                    db.execSQL("UPDATE ${DriveReplicaJournal.STATE} SET enabled=? WHERE id=1",
                        arrayOf(if (prefs.getString(KEY_BACKEND, null) == SyncBackend.GOOGLE_DRIVE.name || context.getSharedPreferences("encrypted_vault_sync", Context.MODE_PRIVATE).getBoolean("enabled", false)) 1 else 0))
                }
            }
        }

    val accountEmail: String? get() = prefs.getString(KEY_ACCOUNT_EMAIL, null)
    val accountName: String? get() = prefs.getString(KEY_ACCOUNT_NAME, null)

    val deviceId: String by lazy {
        val file = File(context.noBackupFilesDir, "drive-writer-id")
        if (file.exists()) UUID.fromString(file.readText()).toString() else {
            // Room's private replica journal is not part of Android's data-transfer backup.
            val old = prefs.getString(KEY_DEVICE_ID, null)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val local = old != null && database.get().openHelper.readableDatabase.query(
                "SELECT 1 FROM ${DriveReplicaJournal.RECORDS} WHERE instr(json, ?) > 0 LIMIT 1",
                arrayOf("\"author\":\"$old\""),
            ).use { it.moveToFirst() }
            val id = if (local) old.toString() else UUID.randomUUID().toString()
            val temp = File.createTempFile("device-", ".tmp", context.noBackupFilesDir)
            try {
                temp.writeText(id)
                java.nio.file.Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally { temp.delete() }
            id
        }
    }

	var intervalMinutes: Int
		get() = options.getInt(KEY_INTERVAL, 360)
		set(value) = options.edit { putInt(KEY_INTERVAL, value) }

	var isWifiOnly: Boolean
		get() = options.getBoolean(KEY_WIFI_ONLY, false)
		set(value) = options.edit { putBoolean(KEY_WIFI_ONLY, value) }

	var isSyncOnStart: Boolean
		get() = options.getBoolean(KEY_SYNC_ON_START, true)
		set(value) = options.edit { putBoolean(KEY_SYNC_ON_START, value) }

	var contentSections: Set<DriveContentSection>
		get() = options.getStringSet(KEY_CONTENT_SECTIONS, null)
			?.mapNotNullTo(hashSetOf()) { runCatching { DriveContentSection.valueOf(it) }.getOrNull() }
			?: DriveContentSection.entries.toSet()
		set(value) {
            if (contentSections != value) {
                invalidate()
                options.edit(commit = true) { putStringSet(KEY_CONTENT_SECTIONS, value.mapTo(hashSetOf()) { it.name }) }
            }
        }

	val backupSections: Set<BackupSection>
		get() = contentSections.flatMapTo(hashSetOf(), DriveContentSection::backupSections) + BackupSection.INDEX

	var lastSyncTimestamp: Long
		get() = prefs.getLong(KEY_LAST_SYNC, 0L)
		set(value) = prefs.edit { putLong(KEY_LAST_SYNC, value) }

	var lastSyncError: String?
		get() = prefs.getString(KEY_LAST_ERROR, null)
		set(value) = prefs.edit { putString(KEY_LAST_ERROR, value) }

	private fun migrateBackend(): SyncBackend {
		val accountType = context.getString(R.string.account_type_sync)
		val account = AccountManager.get(context).getAccountsByType(accountType).firstOrNull()
		val wasActive = account != null && ContentResolver.getMasterSyncAutomatically() && (
			ContentResolver.getSyncAutomatically(account, context.getString(R.string.sync_authority_favourites)) ||
				ContentResolver.getSyncAutomatically(account, context.getString(R.string.sync_authority_history))
			)
		val migrated = if (wasActive) {
			SyncBackend.KAISOKU_SERVER
		} else {
			SyncBackend.NONE
		}
		backend = migrated
		return migrated
	}

	companion object {
		const val KEY_BACKEND = "sync_backend"
		const val KEY_DRIVE_AUTHORIZE = "drive_authorize"
		const val KEY_DRIVE_SYNC_NOW = "drive_sync_now"
		const val KEY_DRIVE_DISCONNECT = "drive_disconnect"
		const val KEY_DRIVE_WIFI_ONLY = "drive_wifi_only"
		const val KEY_DRIVE_INTERVAL = "drive_interval"
		const val KEY_DRIVE_SYNC_ON_START = "drive_sync_on_start"
		const val KEY_DRIVE_CONTENT = "drive_content"

		private const val PREFS_NAME = "google_drive_sync"
		private const val KEY_ACCOUNT_EMAIL = "account_email"
		private const val KEY_ACCOUNT_NAME = "account_name"
		private const val KEY_DEVICE_ID = "device_id"
		private const val KEY_INTERVAL = "interval"
		private const val KEY_WIFI_ONLY = "wifi_only"
		private const val KEY_SYNC_ON_START = "sync_on_start"
		private const val KEY_LAST_SYNC = "last_sync"
		private const val KEY_LAST_ERROR = "last_error"
		private const val KEY_CONTENT_SECTIONS = "content_sections"
	}
}
