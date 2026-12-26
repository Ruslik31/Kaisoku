package org.koitharu.kotatsu.sync.drive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal fun driveCacheKey(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

private fun File.digest(algorithm: String): String {
    val digest = MessageDigest.getInstance(algorithm)
    inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun replaceDriveFile(temp: File, target: File) {
    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

/** The list version identifies the object. A local checksum also detects a damaged or incomplete cache. */
internal class DriveFileTransfer(
    private val api: GoogleDriveApi, cache: File, journal: File, account: String,
    private val generation: String, private val token: String, private val guard: () -> Unit,
    private val progress: (DriveSyncProgress) -> Unit,
) {
    private val objects = File(cache, driveCacheKey(account)).apply { mkdirs() }
    private val intents = File(journal, driveCacheKey(account)).apply { mkdirs() }

    @Serializable private data class Upload(
        val id: String, val baseVersion: String?, val generation: String, val hash: String,
        val session: String? = null, val started: Long = System.currentTimeMillis(),
    )

    private fun objectFile(f: GoogleDriveApi.DriveFile): File =
        File(objects, driveCacheKey(listOf(f.id, requireNotNull(f.version), f.md5Checksum, f.size).joinToString("/")))

    private fun matches(file: File, f: GoogleDriveApi.DriveFile): Boolean = file.isFile &&
        file.length() == f.size?.toLongOrNull() && f.md5Checksum != null && file.digest("MD5") == f.md5Checksum

    suspend fun read(f: GoogleDriveApi.DriveFile): File {
        guard()
        val target = objectFile(f)
        if (matches(target, f)) { target.setLastModified(System.currentTimeMillis()); return target }
        val part = File(objects, target.name + ".part")
        var offset = part.length()
        if (f.size?.toLongOrNull()?.let { offset >= it } == true && !matches(part, f)) { part.delete(); offset = 0 }
        if (!matches(part, f)) {
            val response = try { api.openDownload(token, f.id, offset) }
            catch (e: DriveApiException) {
                if (offset == 0L || e.code != 416) throw e
                offset = 0
                api.openDownload(token, f.id, 0)
            }
            response.use {
                val append = offset > 0 && it.code == 206
                if (append) check(DriveTransferPolicy.contentRangeStart(it.header("Content-Range")) == offset)
                else offset = 0
                FileOutputStream(part, append).use { output ->
                    val input = it.body.byteStream()
                    val buffer = ByteArray(65536)
                    while (true) {
                        guard()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        offset += n
                        DriveRunStats.current.get()?.let { stats -> stats.downloaded += n }
                        progress(DriveSyncProgress(DriveSyncProgress.Stage.DOWNLOADING, offset, f.size?.toLongOrNull() ?: 0))
                    }
                }
            }
        }
        if (!matches(part, f)) { part.delete(); error("Drive file checksum or size changed") }
        check(api.getFile(token, f.id).version == f.version) { "Drive version changed during download" }
        replaceDriveFile(part, target)
        return target
    }

    /** Persist the generated ID before the first POST, including for the schema-1 compatibility copy. */
    suspend fun publish(writer: String, name: String, existing: GoogleDriveApi.DriveFile?, file: File) {
        guard()
        val intent = File(intents, driveCacheKey("$writer/$name") + ".json")
        val pending = if (intent.isFile) Json.decodeFromString<Upload>(intent.readText()) else null
        val md5 = file.digest("MD5")
        val sha = file.digest("SHA-256")
        fun save(upload: Upload) {
            guard()
            val temp = File.createTempFile("upload-", ".tmp", intents)
            try {
                FileOutputStream(temp).use { stream ->
                    stream.write(Json.encodeToString(Upload.serializer(), upload).toByteArray())
                    stream.fd.sync()
                }
                replaceDriveFile(temp, intent)
            } finally { temp.delete() }
        }
        var remote = existing
        if (remote == null && pending != null) {
            remote = try { api.getFile(token, pending.id) } catch (e: DriveApiException) {
                if (e.code != 404) throw e
                null
            }
            // A create committed after our listing. Read and merge it before updating the same object.
            if (remote != null && (remote.name != name || remote.md5Checksum != md5))
                throw DriveApiException(409, "Drive listing changed")
        }
        if (remote != null && remote.md5Checksum == md5 && remote.size?.toLongOrNull() == file.length()) {
            remember(remote, file); intent.delete(); return
        }
        val id = remote?.id ?: pending?.id ?: api.generateId(token)
        val now = System.currentTimeMillis()
        var upload = pending?.takeIf { it.id == id && it.generation == generation && it.hash == sha &&
            it.baseVersion == remote?.version && now - it.started in 0 until 7 * 86400_000L }
            ?: Upload(id, remote?.version, generation, sha).also(::save)
        var offset = 0L
        if (upload.session != null) {
            val state = try { api.queryUpload(checkNotNull(upload.session), file.length()) }
            catch (e: DriveApiException) {
                if (e.code != 404 && e.code != 410) throw e
                upload = upload.copy(session = null).also(::save)
                null
            }
            if (state?.complete == true) {
                verify(id, name, file, md5); intent.delete(); return
            }
            offset = state?.nextOffset ?: 0
        }
        if (upload.session == null) {
            guard()
            val session = api.beginResumableUpload(token, remote?.id, file.length(), name, if (remote == null) id else null)
            upload = upload.copy(session = session).also(::save)
        }
        val length = file.length()
        val session = checkNotNull(upload.session)
        RandomAccessFile(file, "r").use { input ->
            while (offset < length) {
                guard()
                progress(DriveSyncProgress(DriveSyncProgress.Stage.UPLOADING, offset, length))
                input.seek(offset)
                val bytes = ByteArray(minOf(1024 * 1024L, length - offset).toInt())
                input.readFully(bytes)
                val response = try { api.uploadChunk(session, bytes, offset, length) }
                catch (e: DriveApiException) {
                    if (e.code in setOf(404, 410)) save(upload.copy(session = null))
                    throw e
                }
                if (response.complete) break
                check(response.nextOffset in (offset + 1)..length) { "Invalid Drive acknowledgement" }
                offset = response.nextOffset
            }
        }
        guard()
        verify(id, name, file, md5)
        intent.delete()
    }

    private suspend fun verify(id: String, name: String, file: File, md5: String) {
        val actual = api.getFile(token, id)
        check(actual.id == id && actual.name == name && actual.md5Checksum == md5 &&
            actual.size?.toLongOrNull() == file.length()) { "Drive did not confirm the uploaded file" }
        remember(actual, file)
    }

    private fun remember(remote: GoogleDriveApi.DriveFile, file: File) {
        val temp = File.createTempFile("confirmed-", ".tmp", objects)
        try { file.copyTo(temp, overwrite = true); replaceDriveFile(temp, objectFile(remote)) }
        finally { temp.delete() }
    }

    fun trim() {
        var retained = 0L
        for (f in objects.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            retained += f.length()
            if (retained > 256L * 1024 * 1024) f.delete()
        }
    }
}
