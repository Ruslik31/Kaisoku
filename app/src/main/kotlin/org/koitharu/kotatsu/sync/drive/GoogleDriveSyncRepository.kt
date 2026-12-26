package org.koitharu.kotatsu.sync.drive

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.backups.domain.BackupSection
import org.koitharu.kotatsu.sync.extended.drive.ExtendedDriveRepository
import org.koitharu.kotatsu.sync.extended.drive.ExtendedDriveStatus
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

sealed interface DriveSyncResult {
	data object Success : DriveSyncResult
	data object SignInRequired : DriveSyncResult
	data class Error(val message: String?, val retryable: Boolean) : DriveSyncResult
}

data class DriveSyncProgress(val stage: Stage, val transferred: Long = 0L, val total: Long = 0L) {
	enum class Stage { IDLE, AUTHORIZING, DOWNLOADING, MERGING, PREPARING, UPLOADING }
}

@Singleton
class GoogleDriveSyncRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SyncBackendSettings,
    private val auth: GoogleDriveAuth,
    private val api: GoogleDriveApi,
    private val replicaStore: DriveReplicaStore,
    private val extended: ExtendedDriveRepository,
) {
    private val mutex = Mutex()
    private val mutableProgress = MutableStateFlow(DriveSyncProgress(DriveSyncProgress.Stage.IDLE))
    val progress = mutableProgress.asStateFlow()

    suspend fun profile(token: String) = api.about(token).user
    suspend fun storageQuota(): GoogleDriveApi.StorageQuota? {
        val token = (auth.authorize(account = settings.accountEmail) as? DriveAuthorization.Token)?.value
            ?: throw DriveAuthorizationRequiredException()
        val about = api.about(token, storage = true)
        check(about.user.permissionId == settings.permissionId)
        return about.storageQuota
    }

    suspend fun sync(expected: String, automatic: Boolean, resume: Boolean = false): DriveSyncResult =
        run(expected, automatic, resume) {
            (auth.authorize(account = settings.accountEmail) as? DriveAuthorization.Token)?.value
                ?: throw DriveAuthorizationRequiredException()
        }

    internal suspend fun run(expected: String, automatic: Boolean, resume: Boolean,
        tokenProvider: suspend () -> String): DriveSyncResult = mutex.withLock {
        if (expected != settings.generation || settings.backend != SyncBackend.GOOGLE_DRIVE ||
            automatic && (settings.intervalMinutes <= 0 || !android.content.ContentResolver.getMasterSyncAutomatically()) ||
            settings.retryAt > System.currentTimeMillis() || automatic && settings.blocked) return DriveSyncResult.Success
        val config = extended.storage.configuration()
        val extra = config.enabled && (!automatic || config.automatic)
        if (settings.contentSections.isEmpty() && !extra || resume && !extra) return DriveSyncResult.Success
        val job = kotlinx.coroutines.currentCoroutineContext()
        val guard = {
            job.ensureActive()
            if (settings.generation != expected || settings.backend != SyncBackend.GOOGLE_DRIVE)
                throw DriveSelectionChanged()
        }
        val stats = DriveRunStats(guard)
        var lanes = ""
        val started = System.currentTimeMillis()
        fun report(detail: String) = "Drive · $started\n$detail\nrequests=${stats.requests} download=${stats.downloaded} B upload=${stats.uploaded} B" +
            "\nappData=${stats.cloudBytes} B duplicates=${stats.duplicates}" + stats.duplicatesInfo + lanes
        try {
            withContext(Dispatchers.IO + stats.context()) {
                guard()
                mutableProgress.value = DriveSyncProgress(DriveSyncProgress.Stage.AUTHORIZING)
                var token = tokenProvider()
                var refresh = true
                while (true) {
                    try {
                        val user = api.about(token).user
                        guard()
                        if (!settings.acceptLegacy(user, expected)) throw DriveAuthorizationRequiredException()
                        var localFailure: DriveSizeException? = null
                        val sections = settings.contentSections
                        if (!resume && sections.isNotEmpty()) {
                            try { exchange(token, user.permissionId, expected, sections, stats, guard) }
                            catch (e: DriveSizeException) {
                                localFailure = e
                                if (e.section == "manga_preferences" && DriveContentSection.SETTINGS in sections) {
                                    val others = sections - DriveContentSection.SETTINGS
                                    if (others.isNotEmpty()) exchange(token, user.permissionId, expected, others, stats, guard)
                                }
                            }
                        }
                        if (extra) {
                            if (config.permissionId != user.permissionId) throw DriveAuthorizationRequiredException()
                            val result = extended.run(token, user.permissionId, automatic, resume, guard)
                            lanes = result.lanes.entries.joinToString(separator = "", transform = { "\n${it.key}=${it.value.name}" })
                            stats.lastFailure?.let { throw it }
                            if (result.status !in setOf(ExtendedDriveStatus.DISABLED, ExtendedDriveStatus.SUCCESS, ExtendedDriveStatus.READY)) {
                                val message = context.getString(if (ExtendedDriveStatus.RECOVERY_REQUIRED in result.lanes.values)
                                    R.string.extended_drive_recovery else R.string.extended_drive_review)
                                settings.record(expected, message, report(result.status.name), pause = true)
                                return@withContext DriveSyncResult.Error(message, false)
                            }
                        }
                        localFailure?.let { throw it }
                        guard()
                        settings.record(expected, null, report("OK"), success = true)
                        return@withContext DriveSyncResult.Success
                    } catch (e: DriveApiException) {
                        if (e.code != 401 || !refresh) throw e
                        refresh = false
                        auth.clearRejectedToken(token)
                        token = tokenProvider()
                        stats.lastFailure = null
                    }
                }
                @Suppress("UNREACHABLE_CODE") DriveSyncResult.Success
            }
        } catch (_: DriveSelectionChanged) {
            DriveSyncResult.Success
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val http = e as? DriveApiException
            val kind = when (e) {
                is DriveApiException -> e.kind
                is DriveAuthorizationRequiredException -> DriveFailureKind.SIGN_IN
                is DriveSizeException -> DriveFailureKind.LOCAL_LIMIT
                is DriveSchemaException -> DriveFailureKind.UNKNOWN
                is ApiException -> when {
                    DriveAuthorizationErrorPolicy.isApiConsoleSetupError(e.statusCode, e.message) ||
                        e.statusCode == CommonStatusCodes.API_NOT_CONNECTED -> DriveFailureKind.SETUP
                    e.statusCode == CommonStatusCodes.NETWORK_ERROR -> DriveFailureKind.TEMPORARY
                    else -> DriveFailureKind.SIGN_IN
                }
                is java.io.IOException -> if (e.message?.contains("ENOSPC") == true) DriveFailureKind.LOCAL_STORAGE else DriveFailureKind.TEMPORARY
                else -> DriveFailureKind.UNKNOWN
            }
            val detail = when (e) {
                is DriveSizeException -> e.message.orEmpty()
                is DriveSchemaException -> "schema ${e.remoteVersion}"
                else -> ""
            }
            val message = context.getString(kind.title) + if (detail.isEmpty()) "" else " · $detail"
            val next = kind.nextAttempt(settings.failures, System.currentTimeMillis(), http?.retryAfter)
            settings.record(expected, message, report(listOfNotNull(kind.name, http?.operation, http?.code, http?.reason, detail)
                .joinToString(" ")), next, pause = next == 0L)
            if (kind == DriveFailureKind.SIGN_IN) DriveSyncResult.SignInRequired else DriveSyncResult.Error(message, next > 0)
        } finally { mutableProgress.value = DriveSyncProgress(DriveSyncProgress.Stage.IDLE) }
    }

    private suspend fun exchange(token: String, owner: String, generation: String, content: Set<DriveContentSection>,
        stats: DriveRunStats, guard: () -> Unit) {
        val sections = content.flatMapTo(hashSetOf()) { it.backupSections } + BackupSection.INDEX
        val device = settings.deviceId
        // A narrower grant writes a different pair. An existing broad cloud snapshot stays independently readable.
        val writer = if (content.size == DriveContentSection.entries.size) device else java.util.UUID.nameUUIDFromBytes(
            (device + "/" + content.map { it.name }.sorted().joinToString(",")).toByteArray()).toString()
        val transfer = DriveFileTransfer(api, File(context.cacheDir, "drive-objects"), File(context.noBackupFilesDir, "drive-intents"),
            owner, generation, token, guard) { mutableProgress.value = it }
        val files = api.listSyncFiles(token).sortedBy { it.modifiedTime }
        stats.cloudBytes = files.sumOf { it.size?.toLongOrNull() ?: 0L }
        val replicas = mutableListOf<DriveReplica>()
        val bridges = mutableListOf<Pair<GoogleDriveApi.DriveFile, DriveSnapshotCodec.Metadata>>()
        val legacy = mutableListOf<DriveReplicaStore.Legacy>()
        val scope = settings.journalAccount + "/" + sections.map { it.name }.sorted().joinToString(",")
        val dir = File(context.noBackupFilesDir, "drive-sync").apply { mkdirs() }
        val scratch = mutableListOf<File>()
        fun temp(suffix: String) = File.createTempFile("exchange-", suffix, dir).also(scratch::add)
        try {
            for (file in files.filter { it.name != GoogleDriveApi.SYNC_FILE_NAME }) {
                val replica = DriveReplicaCodec.read(transfer.read(file))
                check(file.name == GoogleDriveApi.replicaName(replica.device))
                replicas += replica
            }
            for (file in files.filter { it.name == GoogleDriveApi.SYNC_FILE_NAME }) {
                val backup = temp(".zip")
                val meta = DriveSnapshotCodec.read(transfer.read(file), backup)
                if (meta.replicaBridge) bridges += file to meta
                if ((!meta.replicaBridge || replicas.none { it.device == meta.deviceId }) &&
                    !replicaStore.hasLegacyVersion(scope, file.id, file.version.orEmpty()))
                    legacy += DriveReplicaStore.Legacy(file.id, file.version.orEmpty(), backup, meta)
            }
            guard()
            mutableProgress.value = DriveSyncProgress(DriveSyncProgress.Stage.MERGING)
            val snapshot = replicaStore.merge(settings.journalAccount, device, sections, replicas, legacy, guard)
            val outgoing = snapshot.copy(device = writer, sections = snapshot.sections.toSortedSet(),
                records = snapshot.records.sortedWith(compareBy({ it.section }, { it.key })),
                legacyVersions = snapshot.legacyVersions.toSortedMap())
            fun same(r: DriveReplica) = r.sections == outgoing.sections && r.legacyVersions == outgoing.legacyVersions &&
                r.records.associateBy { it.identity } == outgoing.records.associateBy { it.identity }
            val owned = files.filter { it.name == GoogleDriveApi.replicaName(writer) }
            val copies = bridges.filter { it.second.deviceId == writer }.map { it.first }
            val obsolete = owned.dropLast(1) + copies.dropLast(1)
            stats.duplicates = obsolete.size
            stats.duplicatesInfo = obsolete.joinToString("") { "\ncopy: ${it.modifiedTime} · ${it.size} B" }
            val own = owned.lastOrNull()
            val old = replicas.lastOrNull { it.device == writer }
            mutableProgress.value = DriveSyncProgress(DriveSyncProgress.Stage.PREPARING)
            val payload = temp(".gz")
            DriveReplicaCodec.write(payload, outgoing)
            val fingerprint = DriveSnapshotCodec.sha256(payload)
            val bridge = bridges.lastOrNull { it.second.deviceId == writer }
            val changed = own == null || old == null || !same(old)
            if (changed || bridge?.second?.replicaHash != fingerprint) {
                // An older device may edit a compatibility file. Revalidate the input listing before publishing.
                if (api.listSyncFiles(token).associate { it.id to it.version } != files.associate { it.id to it.version })
                    throw DriveApiException(409, "Drive listing changed")
                if (changed) transfer.publish(writer, GoogleDriveApi.replicaName(writer), own, payload)
                if (bridge?.second?.replicaHash != fingerprint) {
                    guard()
                    val backup = temp(".zip")
                    replicaStore.writeCompatibilityBackup(backup, outgoing)
                    val wrapped = temp(".json")
                    DriveSnapshotCodec.write(wrapped, backup, writer, outgoing.records.maxOfOrNull { it.version / 1000 } ?: 0,
                        replicaStore.replicaSourceSettings(outgoing), replicaBridge = true, replicaHash = fingerprint)
                    transfer.publish(writer, GoogleDriveApi.SYNC_FILE_NAME, bridge?.first, wrapped)
                }
            }
            guard()
            replicaStore.acknowledgeLegacy(scope, outgoing)
        } finally { scratch.forEach(File::delete); transfer.trim() }
    }

    private class DriveSelectionChanged : CancellationException("Drive selection changed")
}
