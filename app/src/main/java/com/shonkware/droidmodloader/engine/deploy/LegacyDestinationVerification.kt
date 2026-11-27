package com.shonkware.droidmodloader.engine.deploy

import com.shonkware.droidmodloader.engine.data.CriticalMetadataFileOperations
import com.shonkware.droidmodloader.engine.data.CriticalMetadataJson.requiredString
import com.shonkware.droidmodloader.engine.data.CriticalMetadataJson.requiredBoolean
import com.shonkware.droidmodloader.engine.data.GameDeploymentConfigRepository
import com.shonkware.droidmodloader.engine.deploy.journal.DeploymentJournalRepository
import com.shonkware.droidmodloader.engine.deploy.journal.DeploymentJournalStatus
import com.shonkware.droidmodloader.engine.deploy.journal.TargetAssociation
import com.shonkware.droidmodloader.engine.deploy.journal.TargetDestinationIdentity
import com.shonkware.droidmodloader.engine.deploy.journal.TargetJournalCodec
import com.shonkware.droidmodloader.engine.deploy.journal.TargetStorageMode
import com.shonkware.droidmodloader.engine.index.ModFileIndexService
import com.shonkware.droidmodloader.engine.install.InstallCancellationSignal
import com.shonkware.droidmodloader.engine.install.InstallCancelledException
import com.shonkware.droidmodloader.engine.io.ProfileStoragePaths
import com.shonkware.droidmodloader.engine.model.DeploymentRecord
import com.shonkware.droidmodloader.engine.service.DeploymentService
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal enum class DestinationCheckCompletion { COMPLETE, INCOMPLETE, STALE, CANCELLED }
internal enum class LegacyAttribution { CONSISTENT_CLAIM, NO_CLAIM, CONFLICTING, INSUFFICIENT }
internal enum class DestinationFileState { MATCHING, DIFFERENT, MISSING, UNREADABLE, UNSAFE, NOT_CHECKED }
internal enum class OriginalBackupState { NOT_REQUIRED, ORIGINAL_UNPROVEN, MISSING, UNREADABLE, UNSAFE, NOT_CHECKED }
internal enum class DestinationRequirement {
    PARTICIPANT_COVERAGE, HISTORICAL_EVIDENCE, CONFLICTING_CLAIMS, UNFINISHED_OPERATION,
    TARGET_SCOPE, PHYSICAL_IDENTITY_UNQUALIFIED, EXISTING_DESTINATION_HISTORY,
    PRESERVATION_REVIEW, MISSING_OUTPUT, UNKNOWN_CONTENT, BACKUP_INTEGRITY,
    UNSAFE_PATH, UNREADABLE_FILE, NOT_CHECKED, WORK_LIMIT, INPUT_CHANGED,
    HISTORICAL_INVENTORY_UNESTABLISHED, SOURCE_ATTRIBUTION_UNVERIFIED
}

internal data class DestinationFileObservation(
    val profileId: String, val role: GameTargetType, val path: String,
    val state: DestinationFileState, val expectedHash: String, val observedHash: String?,
    val backupState: OriginalBackupState, val observedBackupHash: String?
)
internal data class DestinationFinding(
    val requirement: DestinationRequirement, val profileId: String? = null,
    val role: GameTargetType? = null, val path: String? = null
)
internal data class DestinationInputRevision(val path: String, val fingerprint: String?, val isNamespace: Boolean = false)
internal data class DestinationMetadataObservation(val path: String, val state: DeploymentEvidenceState)

/** Observations only. No field grants adoption, restoration or deployment permission.
 * Physical alias/media identity is explicitly unqualified by this host-portable check. */
internal data class LegacyDestinationReport(
    val destination: TargetDestinationIdentity,
    val completion: DestinationCheckCompletion,
    val participantCoverageComplete: Boolean,
    val attribution: LegacyAttribution,
    val historicalEvidence: List<LegacyProfileEvidence>,
    val metadata: List<DestinationMetadataObservation>,
    val association: TargetAssociation?,
    val files: List<DestinationFileObservation>,
    val currentDataPaths: List<String>,
    val currentDataInventoryComplete: Boolean,
    val findings: List<DestinationFinding>,
    val inputs: List<DestinationInputRevision>
)

/** Fixed ceilings apply across discovery and final rechecks, not separately per profile.
 * Lower limits are useful for constrained callers/tests; they cannot raise the ceilings. */
internal data class DestinationVerificationLimits(
    val entries: Int = 200_000, val namespaceBytes: Long = 32L * 1024 * 1024,
    val depth: Int = 64, val hashBytes: Long = 32L * 1024 * 1024 * 1024
) {
    init {
        require(entries in 1..200_000 && namespaceBytes in 1..32L * 1024 * 1024)
        require(depth in 1..64 && hashBytes in 1..32L * 1024 * 1024 * 1024)
    }
}

/** Implementation detail of DeploymentService's staged explicit read. No active callers,
 * writes, directory preparation, startup repair or persistent report store. Run off the
 * UI thread under existing exclusive session admission; external writers are not locked. */
internal class LegacyDestinationVerification(
    private val filesDirectory: File,
    private val externalDirectory: File,
    private val destination: TargetDestinationIdentity,
    protectedDirectories: List<File>,
    private val signal: InstallCancellationSignal,
    private val limits: DestinationVerificationLimits,
    private val metadataOperations: CriticalMetadataFileOperations,
    private val contextStillCurrent: () -> Boolean
) {
    private val protectedDirectories = protectedDirectories.also { require(it.size <= 997) }.toList()
    private val paths = ProfileStoragePaths(filesDirectory, { null }, { destination.gameId })
    private val findings = linkedSetOf<DestinationFinding>()
    private val revisions = linkedMapOf<File, String?>()
    private val metadataStates = linkedMapOf<String, DeploymentEvidenceState>()
    private val directoryIdentities = linkedMapOf<File, Any?>()
    private val namespaces = linkedMapOf<File, List<String>?>()
    private val payloads = linkedMapOf<File, Pair<File, String?>>()
    private var namespaceBytes = 0L
    private var entries = 0
    private var hashBytes = 0L
    private var metadataBytes = 0L
    private var uniqueMetadataBytes = 0L
    private var metadataReads = 0
    private var terminal: Stop? = null
    private var cancellationRequested = false
    private var coverage = true
    private var attribution = LegacyAttribution.INSUFFICIENT
    private var association: TargetAssociation? = null
    private var evidence = emptyList<LegacyProfileEvidence>()
    private val observations = mutableListOf<DestinationFileObservation>()
    private val dataPaths = mutableListOf<String>()
    private var inventoryComplete = false
    private val operations = object : CriticalMetadataFileOperations {
        override fun read(file: File): ByteArray = error("Unbounded verification read")
        override fun readBounded(file: File, maxBytes: Int): ByteArray {
            tick()
            if (++metadataReads > DeploymentEvidenceRead.MAX_RECORDS * 4) stop(DestinationRequirement.WORK_LIMIT)
            safe(file)
            val size = attributes(file)?.size()
            if (size != null && size > maxBytes) stop(DestinationRequirement.WORK_LIMIT)
            val bytes = try { metadataOperations.readBounded(file, maxBytes) }
            catch (cancelled: InstallCancelledException) { cancellationRequested = true; throw cancelled }
            catch (missing: NoSuchFileException) { remember(file, null); throw missing }
            if (bytes.size > maxBytes || metadataBytes + bytes.size > DeploymentEvidenceRead.MAX_CAPTURE_BYTES * 4L) {
                stop(DestinationRequirement.WORK_LIMIT)
            }
            metadataBytes += bytes.size
            if (!revisions.containsKey(file)) {
                uniqueMetadataBytes += bytes.size
                if (uniqueMetadataBytes > DeploymentEvidenceRead.MAX_CAPTURE_BYTES) stop(DestinationRequirement.WORK_LIMIT)
            }
            remember(file, digest(bytes))
            return bytes
        }
        override fun writeAndSync(file: File, bytes: ByteArray): Unit = error("Read-only verification")
        override fun promote(source: File, target: File): Unit = error("Read-only verification")
        override fun syncDirectory(directory: File): Unit = error("Read-only verification")
    }
    private val read = DeploymentEvidenceRead(operations)

    fun inspect(): LegacyDestinationReport {
        var completion = DestinationCheckCompletion.COMPLETE
        try {
            inspectInputs()
            tick()
            recheck()
        } catch (_: InstallCancelledException) {
            completion = DestinationCheckCompletion.CANCELLED
        } catch (stopped: Stop) {
            completion = stopped.completion
            findings.add(DestinationFinding(stopped.requirement))
        } catch (_: IOException) {
            completion = DestinationCheckCompletion.INCOMPLETE
            findings.add(DestinationFinding(DestinationRequirement.NOT_CHECKED))
        } catch (_: IllegalArgumentException) {
            completion = DestinationCheckCompletion.INCOMPLETE
            findings.add(DestinationFinding(DestinationRequirement.TARGET_SCOPE))
        } catch (_: IllegalStateException) {
            completion = DestinationCheckCompletion.INCOMPLETE
            findings.add(DestinationFinding(DestinationRequirement.HISTORICAL_EVIDENCE))
        }
        // Critical metadata deliberately wraps I/O failures. Preserve a cancellation or
        // bounded/stale stop latched before that wrapper, even when no next tick occurs.
        if (cancellationRequested) completion = DestinationCheckCompletion.CANCELLED
        else terminal?.let {
            completion = it.completion
            findings.add(DestinationFinding(it.requirement))
        }
        // Partial/cancelled observations are diagnostic, never an actionable snapshot.
        if (completion != DestinationCheckCompletion.COMPLETE) {
            coverage = false
            inventoryComplete = false
            attribution = LegacyAttribution.INSUFFICIENT
        }
        return LegacyDestinationReport(destination, completion, coverage, attribution, evidence,
            metadataStates.map { DestinationMetadataObservation(it.key, it.value) }, association,
            observations.toList(), dataPaths.toList(), inventoryComplete, findings.toList(),
            revisions.map { DestinationInputRevision(it.key.path, it.value) } +
                namespaces.map { DestinationInputRevision(it.key.path, it.value?.let(::namespaceDigest), isNamespace = true) })
    }

    private fun inspectInputs() {
        tick()
        destination.validate()
        listOf(filesDirectory, externalDirectory).forEach { require(attributes(it)?.isDirectory == true) }
        val exclusions = listOf(filesDirectory, File(externalDirectory, "state"), File(externalDirectory, "downloads")) + protectedDirectories
        require(exclusions.size <= 1_000)
        for (excluded in exclusions) {
            safe(excluded)
            if (overlaps(excluded, File(destination.dataDirectory)) || overlaps(excluded, File(destination.rootDirectory))) {
                stop(DestinationRequirement.TARGET_SCOPE)
            }
        }
        if (destination.mode == TargetStorageMode.SIMULATED) {
            val simulationRoot = File(externalDirectory, "deploy_target").toPath()
            require(File(destination.dataDirectory).toPath().startsWith(simulationRoot) &&
                File(destination.rootDirectory).toPath().startsWith(simulationRoot)) { "Simulation escapes managed namespace" }
        }
        if (destination.mode == TargetStorageMode.PHYSICAL) {
            findings.add(DestinationFinding(DestinationRequirement.PHYSICAL_IDENTITY_UNQUALIFIED))
            val validator = GameTargetValidator()
            val data = validator.validateTarget(destination.gameId, GameTargetType.DATA, destination.dataDirectory, limits.entries)
            val root = validator.validateTarget(destination.gameId, GameTargetType.GAME_ROOT, destination.rootDirectory, limits.entries)
            tick()
            if ((data.findings + root.findings).any { it.code == "TARGET_INSPECTION_LIMIT" }) stop(DestinationRequirement.WORK_LIMIT)
            if (!data.canDeploy || !root.canDeploy || data.canonicalPath != destination.dataDirectory ||
                root.canonicalPath != destination.rootDirectory || validator.validateRelationship(data, root).any {
                    it.severity == GameTargetValidationSeverity.ERROR
                }) stop(DestinationRequirement.TARGET_SCOPE)
        }
        listOf(File(destination.dataDirectory), File(destination.rootDirectory)).forEach {
            require(attributes(it)?.isDirectory == true)
        }
        inspectDestinationRecords()
        val scopes = discoverScopes()
        tick()
        val snapshot = DeploymentService.captureLegacyEvidence(scopes, operations)
        tick()
        if (snapshot.stale) stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        evidence = snapshot.profiles
        for (profile in evidence) inspectBackupNamespace(profile)
        val relevant = evidence.filter { profile ->
            listOf(profile.scope.data, profile.scope.root).any { target ->
                overlaps(File(target.identity.target), File(destination.dataDirectory)) ||
                    overlaps(File(target.identity.target), File(destination.rootDirectory))
            }
        }
        val exact = relevant.filter { it.scope.gameId == destination.gameId &&
            it.scope.data.identity.target == destination.dataDirectory && it.scope.root.identity.target == destination.rootDirectory &&
            (it.scope.data.identity.mode == "simulated") == (destination.mode == TargetStorageMode.SIMULATED) }
        attribution = when {
            relevant.size > 1 || exact.size != relevant.size -> LegacyAttribution.CONFLICTING
            !coverage -> LegacyAttribution.INSUFFICIENT
            relevant.isEmpty() -> LegacyAttribution.NO_CLAIM
            else -> LegacyAttribution.CONSISTENT_CLAIM
        }
        if (attribution == LegacyAttribution.CONFLICTING) findings.add(DestinationFinding(DestinationRequirement.CONFLICTING_CLAIMS))
        if (attribution == LegacyAttribution.NO_CLAIM) findings.add(DestinationFinding(DestinationRequirement.HISTORICAL_EVIDENCE))
        for (profile in relevant) {
            val states = listOf(profile.configuration.state, profile.journal.state, profile.dataManifest.state, profile.rootManifest.state)
            if (states.any { it != DeploymentEvidenceState.VALID && it != DeploymentEvidenceState.VALID_EMPTY }) {
                if (attribution != LegacyAttribution.CONFLICTING) attribution = LegacyAttribution.INSUFFICIENT
                findings.add(DestinationFinding(DestinationRequirement.HISTORICAL_EVIDENCE, profile.scope.profileId))
            }
            val finalRecordCount = profile.journal.value?.resultSummary?.finalRecordCount
            if (finalRecordCount != null && finalRecordCount.toLong() !=
                profile.dataManifest.value.orEmpty().size.toLong() + profile.rootManifest.value.orEmpty().size) {
                if (attribution != LegacyAttribution.CONFLICTING) attribution = LegacyAttribution.INSUFFICIENT
                findings.add(DestinationFinding(DestinationRequirement.HISTORICAL_EVIDENCE, profile.scope.profileId))
            }
            if (profile.journal.value?.status != DeploymentJournalStatus.COMPLETED) {
                if (attribution != LegacyAttribution.CONFLICTING) attribution = LegacyAttribution.INSUFFICIENT
                findings.add(DestinationFinding(DestinationRequirement.UNFINISHED_OPERATION, profile.scope.profileId))
            }
        }
        // Never choose a profile or inspect a foreign payload to resolve ambiguous ownership.
        if (attribution == LegacyAttribution.CONSISTENT_CLAIM) {
            findings.add(DestinationFinding(DestinationRequirement.HISTORICAL_INVENTORY_UNESTABLISHED, exact.single().scope.profileId))
            findings.add(DestinationFinding(DestinationRequirement.SOURCE_ATTRIBUTION_UNVERIFIED, exact.single().scope.profileId))
        }
        if (attribution == LegacyAttribution.CONSISTENT_CLAIM && association?.journal?.completed == null && association?.journal?.pending == null) {
            val profile = exact.single()
            inspectManifest(profile, profile.scope.data, checkNotNull(profile.dataManifest.value))
            inspectManifest(profile, profile.scope.root, checkNotNull(profile.rootManifest.value))
        }
        enumerateData(File(destination.dataDirectory), "", 0, DeploymentEvidenceRead().paths())
        inventoryComplete = true
        val managed = observations.filter { it.role == GameTargetType.DATA }.map { ModFileIndexService.normalizedSourcePath(it.path) }.toSet()
        for (path in dataPaths) if (ModFileIndexService.normalizedSourcePath(path) !in managed) {
            findings.add(DestinationFinding(DestinationRequirement.UNKNOWN_CONTENT, role = GameTargetType.DATA, path = path))
        }
    }

    private fun discoverScopes(): List<LegacyProfileEvidenceScope> {
        val state = File(externalDirectory, "state")
        val profilesFile = File(state, "profiles.json")
        val logical = read.read(profilesFile, externalDirectory) { text ->
            val array = read.array(text)
            if (array.length() > DeploymentEvidenceRead.MAX_RECORDS / 5) stop(DestinationRequirement.WORK_LIMIT)
            read.rows(array)
            val ids = linkedMapOf<String, String>()
            val keys = mutableSetOf<String>()
            for (index in 0 until array.length()) {
                val row = array.getJSONObject(index)
                read.keys(row, setOf("profileId", "profileName", "gameId", "gameDisplayName"), setOf("targetDataPath", "targetRootPath",
                    "realDeployEnabled", "dataPathReselectionRequired", "rootPathReselectionRequired", "iniPresetId", "targetTreeUri", "targetRootTreeUri"))
                val id = row.requiredString("profileId")
                val game = row.requiredString("gameId")
                row.requiredString("profileName"); row.requiredString("gameDisplayName")
                require(game.matches(Regex("[A-Za-z0-9_]+"))) { "Unsafe legacy game key" }
                for (key in listOf("realDeployEnabled", "dataPathReselectionRequired", "rootPathReselectionRequired")) {
                    if (row.has(key)) row.requiredBoolean(key)
                }
                for (key in listOf("targetDataPath", "targetRootPath", "targetTreeUri", "targetRootTreeUri")) {
                    if (row.has(key)) require(row.get(key) is String)
                }
                if (row.has("iniPresetId") && !row.isNull("iniPresetId")) require(row.get("iniPresetId") is String)
                paths.getProfileMembershipFile(game, id) // Validate bounded opaque identities without mutable selection.
                require(ids.put(id, game) == null)
                require(keys.add(paths.getLegacyProfileInternalDir(id).name))
            }
            DeploymentEvidence(DeploymentEvidenceState.VALID, ids)
        }
        tick()
        metadataStates[profilesFile.path] = logical.state
        val profiles = logical.value.orEmpty()
        if (logical.state != DeploymentEvidenceState.VALID) incompleteCoverage()
        val known = profiles.keys.associateBy { paths.getLegacyProfileInternalDir(it).name }
        for (directory in listOf(File(filesDirectory, "profiles"), File(state, "profiles"))) {
            for (child in children(directory)) if (child.name !in known || attributes(child)?.isDirectory != true) incompleteCoverage(child.path)
        }
        // Global deployment remnants have no independently established participant mapping.
        for (file in children(state)) if (deploymentEvidenceName(file.name) || file.name in setOf(
                "game_deployment_configs.json", "installed_mods.json", "plugins.json", "plugins.txt", "loadorder.txt"
            )) incompleteCoverage(file.path)
        val globalMods = File(filesDirectory, "mods")
        if (attributes(globalMods) != null) incompleteCoverage(globalMods.path)
        children(globalMods) // Pin absence or the retained namespace without reading payloads.
        val scopes = mutableListOf<LegacyProfileEvidenceScope>()
        for ((profileId, gameId) in profiles) {
            tick()
            val metadata = File(state, "profiles/${paths.getLegacyProfileInternalDir(profileId).name}")
            val config = GameDeploymentConfigRepository(File(metadata, "game_deployment_configs.json")).readStagedEvidence(read, metadata)
            val journalName = "deployment_journal_${gameId}.json"
            val journalFile = File(metadata, journalName)
            val journal = read.read(journalFile, metadata) { text ->
                val json = read.objectRecord(text)
                read.supports(!json.has("schemaVersion") || json.getInt("schemaVersion") in 1..2)
                val record = DeploymentJournalRepository(journalFile).decode(text)
                read.matches(record.gameId == gameId && record.profileId == profileId)
                DeploymentEvidence(if (record.schemaVersion == 1) DeploymentEvidenceState.INCOMPLETE else DeploymentEvidenceState.VALID, record)
            }
            tick()
            metadataStates[journalFile.path] = journal.state
            metadataStates[File(metadata, "game_deployment_configs.json").path] = config.state
            val expected = mutableSetOf("game_deployment_configs.json", journalName, "deployment_backups")
            val record = journal.value
            if (record != null && record.schemaVersion == 2 && record.dataTarget != null && record.rootTarget != null &&
                record.profileId == profileId && record.gameId == gameId) {
                fun target(role: GameTargetType): LegacyTargetEvidenceScope {
                    val recorded = if (role == GameTargetType.DATA) record.dataTarget else record.rootTarget
                    val identity = DeploymentTargetIdentity(gameId, recorded.mode, recorded.target)
                    val hash = DeploymentService.hashManifestKey(identity.stableKey())
                    val prefix = if (role == GameTargetType.DATA) "deployment_manifest" else "deployment_manifest_root"
                    val manifest = File(metadata, DeploymentService.buildTargetScopedFileNameForIdentity(prefix, identity))
                    val baseline = if (role == GameTargetType.DATA)
                        File(metadata, DeploymentService.buildTargetScopedFileNameForIdentity("data_baseline", identity)) else null
                    expected.add(manifest.name); baseline?.let { expected.add(it.name) }
                    return LegacyTargetEvidenceScope(identity, role, manifest,
                        File(metadata, "deployment_backups/${gameId}_${identity.mode}_$hash/${if (role == GameTargetType.DATA) "data" else "root"}"), baseline)
                }
                val scope = LegacyProfileEvidenceScope(gameId, profileId, metadata, File(metadata, "game_deployment_configs.json"), journalFile,
                    target(GameTargetType.DATA), target(GameTargetType.GAME_ROOT))
                try {
                    scope.validate()
                    listOf(scope.data, scope.root).forEach { safe(File(it.identity.target)) }
                    if (scope.data.identity.mode == "simulated") {
                        val simulated = File(externalDirectory, "deploy_target/profiles/${paths.getLegacyProfileInternalDir(profileId).name}/$gameId")
                        require(scope.data.identity.target == File(simulated, "Data").path && scope.root.identity.target == File(simulated, "GameRoot").path)
                    }
                    scopes.add(scope)
                } catch (_: IllegalArgumentException) { incompleteCoverage(journalFile.path) }
            } else if (journal.state != DeploymentEvidenceState.MISSING) incompleteCoverage(journalFile.path)
            if (config.state !in setOf(DeploymentEvidenceState.VALID, DeploymentEvidenceState.VALID_EMPTY, DeploymentEvidenceState.MISSING)) {
                incompleteCoverage(metadata.path)
            }
            for (child in children(metadata)) if (deploymentEvidenceName(child.name) && child.name !in expected) incompleteCoverage(child.path)
            // Extra configured games can reference the same physical destination even without a journal.
            for (configured in config.value.orEmpty()) if (configured.gameId != gameId) incompleteCoverage(metadata.path)
        }
        return scopes
    }

    private fun inspectDestinationRecords() {
        var ownerCount = 0
        for (mode in TargetStorageMode.entries) {
            val directory = File(filesDirectory, "deployment_targets/${mode.directoryName}/destinations")
            for (owner in children(directory)) {
                if (++ownerCount > DeploymentEvidenceRead.MAX_RECORDS / 5) stop(DestinationRequirement.WORK_LIMIT)
                val journal = File(owner, "journal.json")
                val recorded = read.read(journal, filesDirectory) { text ->
                    val envelope = TargetJournalCodec.decode(text)
                    DeploymentEvidence(DeploymentEvidenceState.VALID, envelope)
                }
                tick()
                val envelope = recorded.value
                if (envelope == null || owner != paths.getDeploymentTargetDirectory(envelope.destination.mode, envelope.destination.rootDirectory)) {
                    incompleteCoverage(journal.path)
                } else if (listOf(envelope.destination.dataDirectory, envelope.destination.rootDirectory).any { other ->
                        overlaps(File(other), File(destination.dataDirectory)) || overlaps(File(other), File(destination.rootDirectory)) }) {
                    findings.add(DestinationFinding(DestinationRequirement.EXISTING_DESTINATION_HISTORY))
                    if (envelope.destination != destination) stop(DestinationRequirement.CONFLICTING_CLAIMS)
                }
            }
        }
        association = DeploymentJournalRepository(paths.getDeploymentTargetJournalFile(destination.mode, destination.rootDirectory))
            .stagedTargetStorage(paths, destination, operations).inspectAssociation()
        tick()
        if (association?.journal?.pending != null) findings.add(DestinationFinding(DestinationRequirement.UNFINISHED_OPERATION))
    }

    private fun inspectBackupNamespace(profile: LegacyProfileEvidence) {
        val targets = listOf(profile.scope.data to profile.dataManifest, profile.scope.root to profile.rootManifest)
        val container = File(profile.scope.metadataDirectory, "deployment_backups")
        val expectedParents = targets.map { it.first.backupDirectory.parentFile!! }
        for (parent in children(container)) {
            if (parent !in expectedParents) { incompleteCoverage(parent.path); continue }
            val target = targets.single { it.first.backupDirectory.parentFile == parent }
            for (role in children(parent)) {
                if (role != target.first.backupDirectory) { incompleteCoverage(role.path); continue }
                val recorded = target.second.value
                if (recorded == null) { incompleteCoverage(role.path); continue }
                val expected = recorded.mapNotNull { it.backupFilePath }.toSet()
                fun inspect(directory: File, depth: Int) {
                    if (depth > limits.depth) stop(DestinationRequirement.WORK_LIMIT)
                    for (child in children(directory)) {
                        if (attributes(child)?.isDirectory == true) inspect(child, depth + 1)
                        else if (child.path !in expected) incompleteCoverage(child.path)
                    }
                }
                inspect(role, 0)
            }
        }
    }

    private fun inspectManifest(profile: LegacyProfileEvidence, target: LegacyTargetEvidenceScope, records: List<DeploymentRecord>) {
        for (record in records) {
            tick()
            if (target.targetType == GameTargetType.GAME_ROOT) {
                val first = ModFileIndexService.normalizedSourcePath(record.normalizedPath).substringBefore('/')
                require(first != ModFileIndexService.normalizedSourcePath(File(destination.dataDirectory).name)) { "Root entry overlaps Data" }
            }
            val file = File(target.identity.target, record.normalizedPath)
            val observed = observe(File(target.identity.target), file)
            val state = if (observed.first == DestinationFileState.MATCHING && !record.hash.equals(observed.second, ignoreCase = true))
                DestinationFileState.DIFFERENT else observed.first
            val backup = record.backupFilePath?.let { observe(target.backupDirectory, File(it)) }
            val backupState = when {
                backup == null && !record.hadPreExistingTargetFile -> OriginalBackupState.NOT_REQUIRED
                backup == null -> OriginalBackupState.NOT_CHECKED
                backup.first == DestinationFileState.MATCHING -> OriginalBackupState.ORIGINAL_UNPROVEN
                else -> when (backup.first) {
                    DestinationFileState.MISSING -> OriginalBackupState.MISSING
                    DestinationFileState.UNSAFE -> OriginalBackupState.UNSAFE
                    DestinationFileState.UNREADABLE -> OriginalBackupState.UNREADABLE
                    else -> OriginalBackupState.NOT_CHECKED
                }
            }
            observations.add(DestinationFileObservation(profile.scope.profileId, target.targetType, record.normalizedPath,
                state, record.hash, observed.second, backupState, backup?.second))
            val requirement = when (state) {
                DestinationFileState.MATCHING -> null
                DestinationFileState.DIFFERENT -> DestinationRequirement.PRESERVATION_REVIEW
                DestinationFileState.MISSING -> DestinationRequirement.MISSING_OUTPUT
                DestinationFileState.UNSAFE -> DestinationRequirement.UNSAFE_PATH
                DestinationFileState.UNREADABLE -> DestinationRequirement.UNREADABLE_FILE
                DestinationFileState.NOT_CHECKED -> DestinationRequirement.NOT_CHECKED
            }
            requirement?.let { findings.add(DestinationFinding(it, profile.scope.profileId, target.targetType, record.normalizedPath)) }
            if (backupState != OriginalBackupState.NOT_REQUIRED) findings.add(DestinationFinding(DestinationRequirement.BACKUP_INTEGRITY,
                profile.scope.profileId, target.targetType, record.normalizedPath))
        }
    }

    private fun observe(root: File, file: File): Pair<DestinationFileState, String?> = try {
        require(file != root && file.toPath().startsWith(root.toPath()))
        val hash = hashFile(file)
        payloads[file] = root to hash
        DestinationFileState.MATCHING to hash
    } catch (_: NoSuchFileException) {
        payloads[file] = root to null
        DestinationFileState.MISSING to null
    } catch (_: IllegalArgumentException) { DestinationFileState.UNSAFE to null }
    catch (_: IOException) { DestinationFileState.UNREADABLE to null }

    private fun hashFile(file: File): String {
        tick()
        val before = attributes(file) ?: throw NoSuchFileException(file.path)
        require(before.isRegularFile)
        val digest = MessageDigest.getInstance("SHA-256")
        FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
            val buffer = ByteBuffer.allocate(64 * 1024)
            while (true) {
                tick()
                val count = channel.read(buffer)
                if (count < 0) break
                hashBytes = Math.addExact(hashBytes, count.toLong())
                if (hashBytes > limits.hashBytes) stop(DestinationRequirement.WORK_LIMIT)
                buffer.flip(); digest.update(buffer); buffer.clear()
            }
        }
        val after = attributes(file)
        if (after == null || before.fileKey() != after.fileKey() || before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime()) {
            stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        }
        return hexadecimal(digest.digest())
    }

    private fun enumerateData(directory: File, prefix: String, depth: Int, validate: (String) -> Unit) {
        if (depth > limits.depth) stop(DestinationRequirement.WORK_LIMIT)
        for (file in children(directory)) {
            tick()
            val relative = prefix + file.name
            val attributes = attributes(file) ?: stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
            if (attributes.isDirectory) enumerateData(file, "$relative/", depth + 1, validate)
            else {
                require(attributes.isRegularFile)
                validate(relative)
                dataPaths.add(relative)
            }
        }
    }

    private fun recheck() {
        tick()
        for ((directory, expected) in namespaces.toMap()) {
            if (children(directory).map { it.name } != expected.orEmpty() || (attributes(directory) == null) != (expected == null)) {
                stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
            }
        }
        for ((file, expected) in revisions.toMap()) {
            val current = try { digest(operations.readBounded(file, DeploymentEvidenceRead.MAX_RECORD_BYTES)) }
            catch (_: NoSuchFileException) { null }
            if (current != expected) stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        }
        for ((file, expected) in payloads) {
            tick()
            require(file.toPath().startsWith(expected.first.toPath()))
            val current = try { hashFile(file) } catch (_: NoSuchFileException) { null }
            if (current != expected.second) stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        }
        val currentAssociation = DeploymentJournalRepository(paths.getDeploymentTargetJournalFile(destination.mode, destination.rootDirectory))
            .stagedTargetStorage(paths, destination, operations).inspectAssociation()
        if (currentAssociation != association) stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        tick()
    }

    private fun children(directory: File): List<File> {
        tick()
        val attributes = attributes(directory)
        if (attributes == null) { namespaces.putIfAbsent(directory, null); return emptyList() }
        require(attributes.isDirectory)
        if (directoryIdentities.containsKey(directory) && directoryIdentities[directory] != attributes.fileKey()) {
            stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        }
        directoryIdentities[directory] = attributes.fileKey()
        val children = mutableListOf<File>()
        Files.newDirectoryStream(directory.toPath()).use { stream ->
            for (entry in stream) {
                tick()
                if (++entries > limits.entries) stop(DestinationRequirement.WORK_LIMIT)
                namespaceBytes += 256L + 8L * entry.toString().length
                if (namespaceBytes > limits.namespaceBytes) stop(DestinationRequirement.WORK_LIMIT)
                val file = entry.toFile()
                safe(file)
                children.add(file)
            }
        }
        children.sortBy { it.name }
        val names = children.map { it.name }
        require(names.map { ModFileIndexService.normalizedSourcePath(it) }.distinct().size == names.size) { "Colliding namespace entries" }
        if (namespaces.containsKey(directory) && namespaces[directory] != names) stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        namespaces[directory] = names
        return children
    }

    private fun incompleteCoverage(path: String? = null) {
        coverage = false
        findings.add(DestinationFinding(DestinationRequirement.PARTICIPANT_COVERAGE, path = path))
    }
    private fun remember(file: File, fingerprint: String?) {
        if (revisions.containsKey(file) && revisions[file] != fingerprint) stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
        revisions[file] = fingerprint
    }
    private fun safe(file: File) {
        require(file.isAbsolute && file == file.canonicalFile) { "Aliased verification path" }
        var parent: File? = file
        while (parent != null) {
            val current = try { Files.readAttributes(parent.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
            catch (_: NoSuchFileException) { null }
            require(current == null || !current.isSymbolicLink)
            parent = parent.parentFile
        }
    }
    private fun attributes(file: File): BasicFileAttributes? {
        safe(file)
        return try { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { null }
    }
    private fun tick() {
        terminal?.let { throw it }
        if (cancellationRequested) throw InstallCancelledException()
        try { signal.throwIfCancellationRequested() }
        catch (cancelled: InstallCancelledException) { cancellationRequested = true; throw cancelled }
        if (!contextStillCurrent()) stop(DestinationRequirement.INPUT_CHANGED, DestinationCheckCompletion.STALE)
    }
    private fun stop(requirement: DestinationRequirement, completion: DestinationCheckCompletion = DestinationCheckCompletion.INCOMPLETE): Nothing {
        val stopped = Stop(requirement, completion)
        terminal = stopped
        throw stopped
    }
    private class Stop(val requirement: DestinationRequirement, val completion: DestinationCheckCompletion) : RuntimeException()
    private fun overlaps(first: File, second: File): Boolean = first.toPath().startsWith(second.toPath()) || second.toPath().startsWith(first.toPath())
    private fun deploymentEvidenceName(name: String): Boolean {
        val normalized = ModFileIndexService.normalizedSourcePath(name)
        return normalized.startsWith("deployment_") || normalized.startsWith("data_baseline")
    }
    private fun namespaceDigest(names: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (name in names) {
            val bytes = name.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(':'.code.toByte())
            digest.update(bytes)
        }
        return hexadecimal(digest.digest())
    }
    private fun digest(bytes: ByteArray): String = hexadecimal(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hexadecimal(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
