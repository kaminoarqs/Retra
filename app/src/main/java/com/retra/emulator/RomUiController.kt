package com.retra.emulator

import android.net.Uri
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.zip.ZipFile
import java.util.zip.ZipInputStream
import com.retra.emulator.MainActivity.Companion.IMPORT_EXTENSIONS
import com.retra.emulator.MainActivity.Companion.MAX_PATCH_BYTES
import com.retra.emulator.MainActivity.Companion.MAX_ROM_BYTES
import com.retra.emulator.MainActivity.Companion.MAX_ZIP_ENTRIES
import com.retra.emulator.MainActivity.Companion.PATCH_EXTENSIONS
import com.retra.emulator.MainActivity.Companion.PLAYABLE_EXTENSIONS
import com.retra.emulator.MainActivity.Companion.ROM_PATCHING_PREF

/**
 * ROM import, patch discovery, archive recovery and native-library UI handoff.
 * Extracted from MainActivity so import/storage work stays off the UI lifecycle.
 */
internal data class ExtractedArchivePayload(
    val romFile: File?,
    val patchFile: File?,
    val romEntryName: String?,
    val patchEntryName: String?
)

internal fun MainActivity.findAutomaticPatchForRom(romId: String, fileName: String, romFile: File): File? {
    if (!prefs.getBoolean(ROM_PATCHING_PREF, true)) return null
    val base = normalizedSaveBase(fileName)
    romFile.parentFile?.let { dir ->
        PATCH_EXTENSIONS.forEach { ext ->
            File(dir, "${romFile.nameWithoutExtension}.$ext").takeIf { it.exists() && it.length() > 0L }?.let { return it }
        }
    }
    prefs.all.keys.filter { it.startsWith("file_name_") }.forEach { key ->
        val id = key.removePrefix("file_name_")
        if (id == romId) return@forEach
        val candidateName = prefs.getString(fileNameKey(id), null) ?: return@forEach
        if (candidateName.substringAfterLast('.', "").lowercase(Locale.US) !in PATCH_EXTENSIONS) return@forEach
        if (normalizedSaveBase(candidateName) != base) return@forEach
        val path = prefs.getString(patchPathKey(id), null) ?: return@forEach
        val patch = File(path)
        if (patch.exists() && patch.length() > 0L) return patch
    }
    return null
}

internal fun MainActivity.launchNativeItem(id: String, title: String, fileName: String, system: String) {
    var launchPath = prefs.getString(contentPathKey(id), null)
    val patchPath = prefs.getString(patchPathKey(id), null)

        // Lazy Central Directory extraction: unpack only this 1 ROM on first tap
    if (launchPath.isNullOrBlank() || !File(launchPath).exists()) {
        val zipUriStr = prefs.getString("zip_cd_uri_$id", null)
        val zipEntryPath = prefs.getString("zip_cd_entry_$id", null)
        if (!zipUriStr.isNullOrBlank() && !zipEntryPath.isNullOrBlank()) {
            try {
                val is7z = prefs.getString("zip_cd_type_$id", "zip") == "7z"          
                val extractedFile = if (is7z) {
                    materialize7zEntryToLibrary(id, Uri.parse(zipUriStr), zipEntryPath) 
                }  else {
                    materializeZipEntryToLibrary(id, Uri.parse(zipUriStr), zipEntryPath)
                }
                launchPath = extractedFile.absolutePath
            } catch (e: Exception) {
                RetraNotice.makeText(
                    this,
                    "Could not extract from archive: ${e.message ?: "archive unavailable"}",
                    RetraNotice.LENGTH_LONG
                ).show()
                requestLocate(id, title, fileName, system)
                return
            }
        }
    }
    
    if (!patchPath.isNullOrBlank() && launchPath.isNullOrBlank()) {
        val patchFile = File(patchPath)
        if (!patchFile.exists()) {
            requestLocate(id, title, fileName, system)
            return
        }

        val storedBasePath = prefs.getString(basePathKey(id), null)
        if (!storedBasePath.isNullOrBlank()) {
            val base = File(storedBasePath)
            if (base.exists()) {
                loadRomFile(base, title, patchFile, id)
                return
            }
        }

        pendingPatchLaunch = PendingPatchLaunch(id, title, patchFile)
        RetraNotice.makeText(
            this,
            "Select the clean/base ROM for this ${patchFile.extension.uppercase(Locale.US)} patch",
            RetraNotice.LENGTH_LONG
        ).show()
        patchBasePicker.launch(arrayOf("*/*"))
        return
    }

    if (!launchPath.isNullOrBlank()) {
        val romFile = File(launchPath)
        if (romFile.exists()) {
            val explicitPatch = patchPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
            val patchFile = explicitPatch ?: findAutomaticPatchForRom(id, fileName, romFile)
            loadRomFile(romFile, title, patchFile, id)
            return
        }
    }

    requestLocate(id, title, fileName, system)
}

internal fun MainActivity.requestLocate(id: String, title: String, fileName: String, system: String) {
    pendingLocate = PendingLocate(id, title, fileName, system)
    prefs.edit().putBoolean(fileAvailableKey(id), false).apply()
    romIdentityStore.setFileAvailable(id, false)
    RetraNotice.makeText(this, "ROM file unavailable • locate $fileName to reconnect your existing data", RetraNotice.LENGTH_LONG).show()
    locatePicker.launch(arrayOf("*/*"))
}

internal fun MainActivity.recoverInterruptedImports() {
    importJournal.pending().forEach { entry ->
        try {
            when (entry.state) {
                ImportJournal.State.PREPARING -> {
                    // No database commit occurred. For a brand-new romId, remove
                    // only transaction-owned library files. Existing records/files
                    // are never deleted during recovery.
                    val existing = entry.romId?.let { romIdentityStore.getById(it) }
                    if (existing == null) {
                        listOfNotNull(entry.launchPath, entry.patchPath).forEach { path ->
                            val file = File(path)
                            val contentRoot = File(filesDir, "library_content").canonicalFile
                            runCatching {
                                if (file.exists() && file.canonicalFile.parentFile == contentRoot) file.delete()
                            }
                        }
                    }
                    importJournal.discard(entry)
                }

                ImportJournal.State.ROM_READY -> {
                    val romId = entry.romId
                    val hash = entry.contentHash
                    if (romId.isNullOrBlank() || hash.isNullOrBlank()) {
                        importJournal.discard(entry)
                        return@forEach
                    }
                    val launch = entry.launchPath?.let(::File)
                    val patch = entry.patchPath?.let(::File)
                    val fileAvailable = launch?.exists() == true || patch?.exists() == true
                    if (!fileAvailable) {
                        importJournal.discard(entry)
                        return@forEach
                    }
                    val previous = romIdentityStore.getById(romId)
                    romIdentityStore.upsert(
                        RomIdentityStore.Record(
                            romId = romId,
                            contentHash = hash,
                            platform = entry.platform.ifBlank { previous?.platform ?: "ROM" },
                            displayName = previous?.displayName ?: entry.displayName.substringBeforeLast('.'),
                            fileName = previous?.fileName ?: entry.displayName,
                            sourceUri = entry.sourceUri,
                            currentFileUri = entry.sourceUri,
                            launchPath = entry.launchPath,
                            patchPath = entry.patchPath,
                            fileSize = entry.fileSize,
                            lastModified = entry.lastModified,
                            archived = false,
                            fileAvailable = true,
                            favorite = previous?.favorite ?: false,
                            categoriesJson = previous?.categoriesJson ?: "[]",
                            playtimeMs = previous?.playtimeMs ?: 0L,
                            finalContentHash = previous?.finalContentHash,
                            legacyIdentityHash = entry.legacyIdentityHash ?: previous?.legacyIdentityHash,
                            createdAt = previous?.createdAt ?: entry.createdAt,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    romIdentityStore.addIdentityAlias(romId, entry.legacyIdentityHash, "recovered_legacy_identity")
                    val committed = importJournal.transition(entry, ImportJournal.State.DATABASE_COMMITTED)
                    importJournal.finish(committed)
                }

                ImportJournal.State.DATABASE_COMMITTED -> importJournal.finish(entry)
                ImportJournal.State.COMPLETE -> importJournal.discard(entry)
            }
        } catch (_: Exception) {
            // Keep the journal for a future retry rather than guessing or
            // deleting user data after an unexpected recovery failure.
        }
    }
}

internal fun MainActivity.importUri(
    uri: Uri,
    forcedId: String? = null,
    forcedTitle: String? = null
): NativeLibraryItem = importUriAll(uri, forcedId, forcedTitle).first()

internal fun MainActivity.importUriAll(
    uri: Uri,
    forcedId: String? = null,
    forcedTitle: String? = null
): List<NativeLibraryItem> {
    val fileInfo = fileOps.queryFileInfo(uri)
    val displayName = fileInfo.first ?: "game.gba"
    val reportedSize = fileInfo.second
    val sourceLastModified = fileOps.queryLastModified(uri)
    val extension = displayName.substringAfterLast('.', "").lowercase(Locale.US)

    if (extension !in IMPORT_EXTENSIONS) {
        throw IllegalArgumentException(
            "Supported: .mgba, .gba, .gbc, .gb, .zip, .7z, .ips, .ups, .bps"
        )
    }

    
        // Fast path: index .zip Central Directory directly from storage (0 MB extracted)
    if (extension == "zip") {
        return indexZipCentralDirectory(uri, displayName, sourceLastModified, forcedId, forcedTitle)
    }
     if (extension == "7z") {
        return index7zCentralDirectory(uri, displayName, sourceLastModified, forcedId, forcedTitle)
    }
    val batchStagingId = UUID.randomUUID().toString()
    val stagingDir = File(cacheDir, "rom_imports/${fileOps.sanitizeFileName(batchStagingId)}").apply { mkdirs() }
    val sourceFile = File(stagingDir, "source.$extension")
    val activeJournals = mutableListOf<ImportJournal.Entry>()

    try {
        copyUriToFile(uri, sourceFile, maxBytesForExtension(extension))
        val copiedSize = sourceFile.length()

        val payloads: List<ExtractedArchivePayload> = when {
            extension == "zip" -> {
                val all = extractAllSupportedFromZip(sourceFile, "payload", stagingDir)
                if (all.isEmpty()) throw IllegalArgumentException("ZIP has no supported ROM or patch")
                if (forcedId != null && all.size > 1) {
                    throw IllegalArgumentException("Choose a single ROM or single-ROM ZIP to reconnect")
                }
                all
            }
            extension == "mgba" && looksLikeZip(sourceFile) -> {
                val extracted = extractSupportedFromZip(sourceFile, "payload", stagingDir)
                if (extracted.romFile == null && extracted.patchFile == null) {
                    throw IllegalArgumentException(".mgba bundle has no supported ROM or patch")
                }
                listOf(extracted)
            }
            extension in PATCH_EXTENSIONS -> listOf(ExtractedArchivePayload(null, sourceFile, null, null))
            extension in PLAYABLE_EXTENSIONS -> listOf(ExtractedArchivePayload(sourceFile, null, null, null))
            else -> emptyList()
        }

        if (payloads.isEmpty()) throw IllegalArgumentException("Import has no usable ROM or patch")

        val importedItems = mutableListOf<NativeLibraryItem>()
        val sourceUri = uri.toString()
        fileOps.tryPersistReadPermission(uri)

        for (payload in payloads) {
            val stagedLaunch = payload.romFile
            val stagedPatch = payload.patchFile
            val system = stagedLaunch?.let { inferSystemFromExtension(it.extension.lowercase(Locale.US)) } ?: "PATCH"
            val entryDisplayName = payload.romEntryName
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: displayName

            var journal = importJournal.begin(sourceUri, entryDisplayName)
            activeJournals.add(journal)

            val cachedRecord = if (
                forcedId == null && stagedPatch == null && extension in PLAYABLE_EXTENSIONS &&
                reportedSize > 0L && sourceLastModified > 0L
            ) {
                romIdentityStore.findByFingerprint(sourceUri, reportedSize, sourceLastModified)
            } else null

            val legacyIdentityHash = if (stagedLaunch != null && stagedPatch != null) {
                legacyBundleIdentityHash(stagedLaunch, stagedPatch)
            } else null
            val contentHash = cachedRecord?.contentHash ?: contentIdentityHash(stagedLaunch, stagedPatch)
            val existingByHash = cachedRecord ?: romIdentityStore.findByHash(system, contentHash)
                ?: legacyIdentityHash?.let { romIdentityStore.findByHash(system, it) }
            val forcedRecord = forcedId?.let { romIdentityStore.getById(it) }
            val expectedForcedHash = forcedRecord?.contentHash?.takeIf { it.isNotBlank() }
                ?: forcedId?.let { prefs.getString(contentHashKey(it), null) }?.takeIf { it.isNotBlank() }

            if (!expectedForcedHash.isNullOrBlank() &&
                !expectedForcedHash.equals(contentHash, ignoreCase = true) &&
                forcedRecord?.legacyIdentityHash?.equals(contentHash, ignoreCase = true) != true
            ) {
                throw IllegalArgumentException("Selected file does not match this ROM")
            }

            val resolvedRecord = if (forcedId == null) existingByHash else forcedRecord
            val resolvedId = forcedId ?: resolvedRecord?.romId ?: UUID.randomUUID().toString()
            val title = forcedTitle
                ?: resolvedRecord?.displayName?.takeIf { it.isNotBlank() }
                ?: entryDisplayName.substringBeforeLast('.').ifBlank { "ROM" }
            val restoredArchived = resolvedRecord?.archived == true
            val reusedExisting = resolvedRecord != null

            val contentDir = File(filesDir, "library_content").apply { mkdirs() }
            fun targetFor(staged: File?, role: String): File? {
                if (staged == null) return null
                val ext = staged.extension.lowercase(Locale.US).ifBlank { if (role == "rom") "gba" else "bin" }
                val suffix = when {
                    role == "rom" && stagedPatch != null -> "_rom"
                    role == "patch" && stagedLaunch != null -> "_patch"
                    else -> ""
                }
                val previousPath = when (role) {
                    "rom" -> resolvedRecord?.launchPath
                    "patch" -> resolvedRecord?.patchPath
                    else -> null
                }
                val previousFile = previousPath?.let(::File)?.takeIf {
                    it.parentFile?.absolutePath == contentDir.absolutePath &&
                        it.extension.equals(ext, ignoreCase = true)
                }
                return previousFile ?: File(contentDir, "${fileOps.sanitizeFileName(resolvedId)}$suffix.$ext")
            }

            val launchTarget = targetFor(stagedLaunch, "rom")
            val patchTarget = targetFor(stagedPatch, "patch")
            val effectiveSize = stagedLaunch?.length() ?: stagedPatch?.length() ?: reportedSize.coerceAtLeast(copiedSize)

            journal = importJournal.transition(
                journal,
                ImportJournal.State.PREPARING,
                platform = system,
                romId = resolvedId,
                contentHash = contentHash,
                legacyIdentityHash = legacyIdentityHash,
                launchPath = launchTarget?.absolutePath,
                patchPath = patchTarget?.absolutePath,
                fileSize = effectiveSize,
                lastModified = sourceLastModified
            )

            if (stagedLaunch != null && launchTarget != null) fileOps.atomicCopyVerified(stagedLaunch, launchTarget)
            if (stagedPatch != null && patchTarget != null) fileOps.atomicCopyVerified(stagedPatch, patchTarget)

            journal = importJournal.transition(journal, ImportJournal.State.ROM_READY)

            importedItems.add(
                NativeLibraryItem(
                    id = resolvedId,
                    title = title,
                    fileName = entryDisplayName,
                    size = effectiveSize,
                    lastModified = sourceLastModified,
                    system = system,
                    sourceExtension = extension,
                    launchPath = launchTarget?.absolutePath,
                    patchPath = patchTarget?.absolutePath,
                    contentHash = contentHash,
                    sourceUri = sourceUri,
                    legacyIdentityHash = legacyIdentityHash,
                    importTransactionId = journal.transactionId,
                    reusedExisting = reusedExisting,
                    restoredArchived = restoredArchived
                )
            )
        }

        return importedItems
    } catch (error: Exception) {
        activeJournals.forEach { runCatching { importJournal.discard(it) } }
        throw error
    } finally {
        stagingDir.deleteRecursively()
    }
}

internal fun MainActivity.preparePatchBaseRom(uri: Uri, patchId: String): File {
    val displayName = fileOps.queryDisplayName(uri) ?: "base.gba"
    val extension = displayName.substringAfterLast('.', "").lowercase(Locale.US)

    if (extension !in PLAYABLE_EXTENSIONS && extension != "zip") {
        throw IllegalArgumentException("Choose a .gba, .gbc, .gb, .mgba, or .zip base ROM")
    }

    val baseDir = File(filesDir, "patch_bases").apply { mkdirs() }
    val sourceFile = File(baseDir, "${fileOps.sanitizeFileName(patchId)}_source.$extension")
    copyUriToFile(uri, sourceFile, maxBytesForExtension(extension))

    if (extension == "zip" || (extension == "mgba" && looksLikeZip(sourceFile))) {
        val extracted = extractSupportedFromZip(sourceFile, "${patchId}_base", baseDir)
        sourceFile.delete()
        return extracted.romFile
            ?: throw IllegalArgumentException("Archive does not contain a playable ROM")
    }

    return sourceFile
}

internal fun MainActivity.extractSupportedFromZip(
    zipFile: File,
    id: String,
    outputDir: File
): ExtractedArchivePayload {
    var romFile: File? = null
    var patchFile: File? = null
    var romEntryName: String? = null
    var patchEntryName: String? = null
    var entryCount = 0

    ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            entryCount++
            if (entryCount > MAX_ZIP_ENTRIES) {
                throw IllegalArgumentException("Archive has too many files")
            }

            if (entry.isDirectory) {
                zip.closeEntry()
                continue
            }

            val entryName = entry.name.substringAfterLast('/')
            val ext = entryName.substringAfterLast('.', "").lowercase(Locale.US)

            if (romFile == null && ext in PLAYABLE_EXTENSIONS) {
                val out = File(
                    outputDir,
                    "${fileOps.sanitizeFileName(id)}_rom.${if (ext.isBlank()) "gba" else ext}"
                )
                copyLimited(zip, out, MAX_ROM_BYTES)
                romFile = out
                romEntryName = entryName
            } else if (patchFile == null && ext in PATCH_EXTENSIONS) {
                val out = File(outputDir, "${fileOps.sanitizeFileName(id)}_patch.$ext")
                copyLimited(zip, out, MAX_PATCH_BYTES)
                patchFile = out
                patchEntryName = entryName
            }

            zip.closeEntry()
        }
    }

    return ExtractedArchivePayload(
        romFile = romFile,
        patchFile = patchFile,
        romEntryName = romEntryName,
        patchEntryName = patchEntryName
    )
}

internal fun MainActivity.extractAllSupportedFromZip(
    zipFile: File,
    id: String,
    outputDir: File,
    maxEntries: Int = MAX_ZIP_ENTRIES.coerceAtLeast(2000)
): List<ExtractedArchivePayload> {
    val romPayloads = mutableListOf<ExtractedArchivePayload>()
    var singlePatchFile: File? = null
    var singlePatchEntryName: String? = null
    var entryCount = 0

    ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            entryCount++
            if (entryCount > maxEntries) throw IllegalArgumentException("Archive has too many files")
            if (entry.isDirectory) {
                zip.closeEntry()
                continue
            }

            val entryName = entry.name.substringAfterLast('/')
            val ext = entryName.substringAfterLast('.', "").lowercase(Locale.US)

            if (ext in PLAYABLE_EXTENSIONS) {
                val out = File(
                    outputDir,
                    "${fileOps.sanitizeFileName("${id}_${romPayloads.size}")}_rom.${if (ext.isBlank()) "gba" else ext}"
                )
                copyLimited(zip, out, MAX_ROM_BYTES)
                romPayloads.add(ExtractedArchivePayload(out, null, entryName, null))
            } else if (singlePatchFile == null && ext in PATCH_EXTENSIONS) {
                val out = File(outputDir, "${fileOps.sanitizeFileName(id)}_patch.$ext")
                copyLimited(zip, out, MAX_PATCH_BYTES)
                singlePatchFile = out
                singlePatchEntryName = entryName
            }
            zip.closeEntry()
        }
    }

    if (romPayloads.size == 1 && singlePatchFile != null) {
        return listOf(romPayloads[0].copy(patchFile = singlePatchFile, patchEntryName = singlePatchEntryName))
    }
    if (romPayloads.isEmpty() && singlePatchFile != null) {
        return listOf(ExtractedArchivePayload(null, singlePatchFile, null, singlePatchEntryName))
    }
    return romPayloads
}

internal fun MainActivity.indexZipCentralDirectory(
    uri: Uri,
    archiveDisplayName: String,
    sourceLastModified: Long,
    forcedId: String?,
    forcedTitle: String?
): List<NativeLibraryItem> {
    fileOps.tryPersistReadPermission(uri)
    val sourceUri = uri.toString()
    val importedItems = mutableListOf<NativeLibraryItem>()

    val pfd = contentResolver.openFileDescriptor(uri, "r")
        ?: throw IllegalStateException("Unable to open ZIP file")

    pfd.use { descriptor ->
    FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
    ZipFile.Builder().setSeekableByteChannel(channel).get().use { zip ->
            val entries = zip.entries
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val fullEntryPath = entry.name
                val entryFileName = fullEntryPath.substringAfterLast('/').substringAfterLast('\\').trim()
                if (entryFileName.isBlank()) continue

                val ext = entryFileName.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext !in PLAYABLE_EXTENSIONS) continue

                val system = inferSystemFromExtension(ext)
                val entrySize = entry.size.coerceAtLeast(0L)
                // Lightweight deterministic hash from Central Directory CRC32 + uncompressed size
                val cdHash = "zip_cd_${java.lang.Long.toHexString(entry.crc)}_$entrySize"

                val existingByHash = romIdentityStore.findByHash(system, cdHash)
                val forcedRecord = forcedId?.let { romIdentityStore.getById(it) }
                val resolvedRecord = if (forcedId == null) existingByHash else forcedRecord
                val resolvedId = forcedId ?: resolvedRecord?.romId ?: UUID.randomUUID().toString()

                val title = forcedTitle
                    ?: resolvedRecord?.displayName?.takeIf { it.isNotBlank() }
                    ?: entryFileName.substringBeforeLast('.').ifBlank { archiveDisplayName.substringBeforeLast('.') }

                // Store lightweight Central Directory pointer for on-demand launch
                prefs.edit()
                    .putString("zip_cd_uri_$resolvedId", sourceUri)
                    .putString("zip_cd_entry_$resolvedId", fullEntryPath)
                    .apply()

                importedItems.add(
                    NativeLibraryItem(
                        id = resolvedId,
                        title = title,
                        fileName = entryFileName,
                        size = entrySize,
                        lastModified = sourceLastModified,
                        system = system,
                        sourceExtension = "zip",
                        launchPath = resolvedRecord?.launchPath,
                        patchPath = resolvedRecord?.patchPath,
                        contentHash = cdHash,
                        sourceUri = sourceUri,
                        legacyIdentityHash = null,
                        importTransactionId = null,
                        reusedExisting = resolvedRecord != null,
                        restoredArchived = resolvedRecord?.archived == true
                    )
                   )
               }
            }
         }
       }
    if (importedItems.isEmpty()) {
        throw IllegalArgumentException("ZIP has no supported ROMs")
    }
    if (forcedId != null && importedItems.size > 1) {
        throw IllegalArgumentException("Choose a single ROM or single-ROM ZIP to reconnect")
    }

    return importedItems
}

internal fun MainActivity.materializeZipEntryToLibrary(
    id: String,
    zipUri: Uri,
    entryPath: String
): File {
    val contentDir = File(filesDir, "library_content").apply { mkdirs() }
    val ext = entryPath.substringAfterLast('.', "gba").lowercase(Locale.US).ifBlank { "gba" }
    val targetFile = File(contentDir, "${fileOps.sanitizeFileName(id)}.$ext")

    val pfd = contentResolver.openFileDescriptor(zipUri, "r")
        ?: throw IllegalStateException("Unable to open source ZIP")

    pfd.use { descriptor ->
    FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
    ZipFile.Builder().setSeekableByteChannel(channel).get().use { zip ->
            val entry = zip.getEntry(entryPath)
                ?: throw IllegalStateException("ROM entry missing inside ZIP")
            zip.getInputStream(entry).use { input ->
                copyLimited(input, targetFile, MAX_ROM_BYTES)
            }
        }
    }
 }

// Upgrade stored path & real SHA-256 content hash now that the single ROM is unpacked
    val realHash = contentIdentityHash(targetFile, null)
    prefs.edit()
        .putString(contentPathKey(id), targetFile.absolutePath)
        .putString(contentHashKey(id), realHash)
        .putBoolean(fileAvailableKey(id), true)
        .remove("zip_cd_uri_$id")
        .remove("zip_cd_entry_$id")
        .apply()

    romIdentityStore.getById(id)?.let { existing ->
        romIdentityStore.upsert(
            existing.copy(
                contentHash = realHash,
                launchPath = targetFile.absolutePath,
                fileSize = targetFile.length(),
                fileAvailable = true,
                updatedAt = System.currentTimeMillis()
            )
        )
        romIdentityStore.addIdentityAlias(id, existing.contentHash, "zip_central_directory_crc")
    }

    return targetFile
}
    internal fun MainActivity.index7zCentralDirectory(
    uri: Uri,
    archiveDisplayName: String,
    sourceLastModified: Long,
    forcedId: String?,
    forcedTitle: String?
    List<NativeLibraryItem> {
    fileOps.tryPersistReadPermission(uri)
    val sourceUri = uri.toString()
    val importedItems = mutableListOf<NativeLibraryItem>()

    val pfd = contentResolver.openFileDescriptor(uri, "r")
        ?: throw IllegalStateException("Unable to open 7z file")

    pfd.use { descriptor ->
        FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
            SevenZFile.Builder().setSeekableByteChannel(channel).get().use { sevenZ ->
                for (entry in sevenZ.entries) {
                    if (entry.isDirectory) continue

                    val fullEntryPath = entry.name ?: continue
                    val entryFileName = fullEntryPath.substringAfterLast('/').substringAfterLast('\\').trim()
                    if (entryFileName.isBlank()) continue

                    val ext = entryFileName.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext !in PLAYABLE_EXTENSIONS) continue

                    val system = inferSystemFromExtension(ext)
                    val entrySize = entry.size.coerceAtLeast(0L)
                    val cdHash = "7z_cd_${java.lang.Long.toHexString(entry.crcValue)}_$entrySize"

                    val existingByHash = romIdentityStore.findByHash(system, cdHash)
                    val forcedRecord = forcedId?.let { romIdentityStore.getById(it) }
                    val resolvedRecord = if (forcedId == null) existingByHash else forcedRecord
                    val resolvedId = forcedId ?: resolvedRecord?.romId ?: UUID.randomUUID().toString()

                    val title = forcedTitle
                        ?: resolvedRecord?.displayName?.takeIf { it.isNotBlank() }
                        ?: entryFileName.substringBeforeLast('.').ifBlank { archiveDisplayName.substringBeforeLast('.') }

                    prefs.edit()
                        .putString("zip_cd_uri_$resolvedId", sourceUri)
                        .putString("zip_cd_entry_$resolvedId", fullEntryPath)
                        .putString("zip_cd_type_$resolvedId", "7z")
                        .apply()

                    importedItems.add(
                        NativeLibraryItem(
                            id = resolvedId,
                            title = title,
                            fileName = entryFileName,
                            size = entrySize,
                            lastModified = sourceLastModified,
                            system = system,
                            sourceExtension = "7z",
                            launchPath = resolvedRecord?.launchPath,
                            patchPath = resolvedRecord?.patchPath,
                            contentHash = cdHash,
                            sourceUri = sourceUri,
                            legacyIdentityHash = null,
                            importTransactionId = null,
                            reusedExisting = resolvedRecord != null,
                            restoredArchived = resolvedRecord?.archived == true
                        )
                    )
                }
            }
        }
    }

    if (importedItems.isEmpty()) {
        throw IllegalArgumentException("7z has no supported ROMs")
    }
    if (forcedId != null && importedItems.size > 1) {
        throw IllegalArgumentException("Choose a single ROM or single-ROM archive to reconnect")
    }

    return importedItems
}

internal fun MainActivity.materialize7zEntryToLibrary(
    id: String,
    archiveUri: Uri,
    entryPath: String
): File {
    val contentDir = File(filesDir, "library_content").apply { mkdirs() }
    val ext = entryPath.substringAfterLast('.', "gba").lowercase(Locale.US).ifBlank { "gba" }
    val targetFile = File(contentDir, "${fileOps.sanitizeFileName(id)}.$ext")

    val pfd = contentResolver.openFileDescriptor(archiveUri, "r")
        ?: throw IllegalStateException("Unable to open source 7z")

    pfd.use { descriptor ->
        FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
            SevenZFile.Builder().setSeekableByteChannel(channel).get().use { sevenZ ->
                var found = false
                while (true) {
                    val entry = sevenZ.nextEntry ?: break
                    if (entry.name == entryPath) {
                        sevenZ.getInputStream(entry).use { input ->
                            copyLimited(input, targetFile, MAX_ROM_BYTES)
                        }
                        found = true
                        break
                    }
                }
                if (!found) {
                    throw IllegalStateException("ROM entry missing inside 7z")
                }
            }
        }
    }

    val realHash = contentIdentityHash(targetFile, null)
    prefs.edit()
        .putString(contentPathKey(id), targetFile.absolutePath)
        .putString(contentHashKey(id), realHash)
        .putBoolean(fileAvailableKey(id), true)
        .remove("zip_cd_uri_$id")
        .remove("zip_cd_entry_$id")
        .remove("zip_cd_type_$id")
        .apply()

    romIdentityStore.getById(id)?.let { existing ->
        romIdentityStore.upsert(
            existing.copy(
                contentHash = realHash,
                launchPath = targetFile.absolutePath,
                fileSize = targetFile.length(),
                fileAvailable = true,
                updatedAt = System.currentTimeMillis()
            )
        )
        romIdentityStore.addIdentityAlias(id, existing.contentHash, "7z_central_directory_crc")
    }

    return targetFile
}

    
    

internal fun MainActivity.copyLimited(input: java.io.InputStream, target: File, maxBytes: Long) {
    target.parentFile?.mkdirs()
    var total = 0L
    val buffer = ByteArray(64 * 1024)

    try {
        FileOutputStream(target).use { output ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalArgumentException("File is too large")
                }
                output.write(buffer, 0, read)
            }
        }
    } catch (e: Exception) {
        target.delete()
        throw e
    }
}

internal fun MainActivity.copyUriToFile(uri: Uri, target: File, maxBytes: Long) {
    val input = contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("Unable to read selected file")
    input.use { copyLimited(it, target, maxBytes) }
}

internal fun MainActivity.looksLikeZip(file: File): Boolean {
    if (!file.exists() || file.length() < 4) return false
    FileInputStream(file).use { input ->
        val header = ByteArray(4)
        if (input.read(header) != 4) return false
        return header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte() || header[2] == 0x07.toByte()) &&
            (header[3] == 0x04.toByte() || header[3] == 0x06.toByte() || header[3] == 0x08.toByte())
    }
}

internal fun MainActivity.maxBytesForExtension(extension: String): Long {
    return when (extension) {
        in PATCH_EXTENSIONS -> MAX_PATCH_BYTES
        "zip" -> 1024L * 1024L * 1024L
        "mgba" -> MAX_ROM_BYTES + MAX_PATCH_BYTES
        else -> MAX_ROM_BYTES
    }
}

internal fun MainActivity.inferSystemFromExtension(extension: String): String {
    return when (extension.lowercase(Locale.US)) {
        "gba" -> "GBA"
        "gbc" -> "GBC"
        "gb" -> "GB"
        "ips", "ups", "bps" -> "PATCH"
        "zip" -> "ARCHIVE"
        "mgba" -> "mGBA"
        else -> "ROM"
    }
}

internal fun MainActivity.persistNativeItem(item: NativeLibraryItem) {
    val editor = prefs.edit()
        .putString(titleKey(item.id), item.title)
        .putString(fileNameKey(item.id), item.fileName)
        .putString(systemKey(item.id), item.system)
        .putString(sourceExtensionKey(item.id), item.sourceExtension)
        .putString(contentHashKey(item.id), item.contentHash)
        .putString(sourceUriKey(item.id), item.sourceUri)
        .putBoolean(archivedKey(item.id), false)
        .putBoolean(fileAvailableKey(item.id), true)

    if (item.launchPath != null) editor.putString(contentPathKey(item.id), item.launchPath)
    else editor.remove(contentPathKey(item.id))

    if (item.patchPath != null) editor.putString(patchPathKey(item.id), item.patchPath)
    else editor.remove(patchPathKey(item.id))

    editor.apply()

    val now = System.currentTimeMillis()
    val previous = romIdentityStore.getById(item.id)
    romIdentityStore.upsert(
        RomIdentityStore.Record(
            romId = item.id,
            contentHash = item.contentHash,
            platform = item.system,
            displayName = item.title,
            fileName = item.fileName,
            sourceUri = item.sourceUri,
            currentFileUri = item.sourceUri,
            launchPath = item.launchPath,
            patchPath = item.patchPath,
            fileSize = item.size,
            lastModified = item.lastModified,
            archived = false,
            fileAvailable = item.launchPath?.let { File(it).exists() }
                ?: item.patchPath?.let { File(it).exists() }
                ?: !prefs.getString("zip_cd_uri_${item.id}", null).isNullOrBlank(),
            favorite = previous?.favorite ?: false,
            categoriesJson = previous?.categoriesJson ?: "[]",
            playtimeMs = previous?.playtimeMs ?: statistics.storedPlaytimeMs(item.id),
            finalContentHash = if (item.launchPath != null && item.patchPath != null) item.contentHash else previous?.finalContentHash,
            legacyIdentityHash = item.legacyIdentityHash ?: previous?.legacyIdentityHash,
            createdAt = previous?.createdAt ?: now,
            updatedAt = now
        )
    )
    romIdentityStore.addIdentityAlias(item.id, item.legacyIdentityHash, "legacy_bundle_v1")
    previous?.contentHash?.takeIf { it.isNotBlank() && !it.equals(item.contentHash, true) }?.let {
        romIdentityStore.addIdentityAlias(item.id, it, "previous_content_hash")
    }

    item.importTransactionId?.let { transactionId ->
        importJournal.find(transactionId)?.let { pending ->
            val committed = importJournal.transition(pending, ImportJournal.State.DATABASE_COMMITTED)
            importJournal.finish(committed)
        }
    }
}

internal fun MainActivity.notifyWebImported(item: NativeLibraryItem, replaceExisting: Boolean = false) {
    val json = JSONObject().apply {
        put("id", item.id)
        put("title", item.title)
        put("fileName", item.fileName)
        put("size", item.size)
        put("lastModified", item.lastModified)
        put("system", item.system)
        put("native", true)
        put("replaceExisting", replaceExisting)
        put("contentHash", item.contentHash)
        put("reusedExisting", item.reusedExisting)
        put("restoredArchived", item.restoredArchived)
    }

    binding.webView.evaluateJavascript(
        "window.retraNativeFileImported && window.retraNativeFileImported(${jsQuote(json.toString())})",
        null
    )
}
