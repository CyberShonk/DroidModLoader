package com.shonkware.droidmodloader.engine.service

import com.shonkware.droidmodloader.engine.data.CriticalMetadataFileOperations
import com.shonkware.droidmodloader.engine.data.DeploymentManifestRepository
import com.shonkware.droidmodloader.engine.data.GameDeploymentConfigRepository
import com.shonkware.droidmodloader.engine.data.SystemCriticalMetadataFileOperations
import com.shonkware.droidmodloader.engine.deploy.*
import com.shonkware.droidmodloader.engine.deploy.journal.*
import com.shonkware.droidmodloader.engine.install.InstallCancellationSignal
import com.shonkware.droidmodloader.engine.install.InstallCancelledException
import com.shonkware.droidmodloader.engine.io.ProfileStoragePaths
import com.shonkware.droidmodloader.engine.model.DeploymentRecord
import com.shonkware.droidmodloader.engine.model.GameDeploymentConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

class LegacyDestinationVerificationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `unique completed claim observes both roles without granting authority or writing`() {
        val fixture = fixture()
        val before = snapshot()
        val report = inspect(fixture)
        assertEquals(before, snapshot())
        assertEquals(DestinationCheckCompletion.COMPLETE, report.completion)
        assertTrue(report.participantCoverageComplete)
        assertEquals(LegacyAttribution.CONSISTENT_CLAIM, report.attribution)
        assertEquals(listOf("settings.ini", "root.ini"), report.files.map { it.path })
        assertTrue(report.files.all { it.state == DestinationFileState.MATCHING && it.backupState == OriginalBackupState.NOT_REQUIRED })
        assertTrue(report.currentDataInventoryComplete)
        assertTrue(report.inputs.any { it.isNamespace && it.path == File(fixture.external, "state/profiles").path && it.fingerprint != null })
        assertTrue(report.currentDataPaths.containsAll(listOf("settings.ini", "falloutnv.esm")))
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.PHYSICAL_IDENTITY_UNQUALIFIED })
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.HISTORICAL_INVENTORY_UNESTABLISHED })
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.SOURCE_ATTRIBUTION_UNVERIFIED })
        assertTrue(report.findings.any { it.path == "falloutnv.esm" && it.requirement == DestinationRequirement.UNKNOWN_CONTENT })
        assertEquals(report, inspect(fixture))
    }

    @Test fun `unhashed legacy original is observed not certified and does not erase history`() {
        val fixture = fixture(backup = true)
        val report = inspect(fixture)
        assertEquals(LegacyAttribution.CONSISTENT_CLAIM, report.attribution)
        val file = report.files.single { it.role == GameTargetType.DATA }
        assertEquals(OriginalBackupState.ORIGINAL_UNPROVEN, file.backupState)
        assertEquals(hash("original"), file.observedBackupHash)
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.BACKUP_INTEGRITY && it.path == "settings.ini" })
        assertEquals("original", fixture.backup.readText())
    }

    @Test fun `changed Data and Root remain observations for later preservation review`() {
        val fixture = fixture()
        fixture.dataFile.writeText("new data")
        fixture.rootFile.writeText("new root")
        val report = inspect(fixture)
        assertEquals(LegacyAttribution.CONSISTENT_CLAIM, report.attribution)
        assertTrue(report.files.all { it.state == DestinationFileState.DIFFERENT })
        assertEquals(2, report.findings.count { it.requirement == DestinationRequirement.PRESERVATION_REVIEW })
        assertEquals("new data", fixture.dataFile.readText())
    }

    @Test fun `missing output is not a deletion capture`() {
        val fixture = fixture()
        assertTrue(fixture.dataFile.delete())
        val report = inspect(fixture)
        assertEquals(DestinationFileState.MISSING, report.files.first().state)
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.MISSING_OUTPUT })
        assertFalse(fixture.dataFile.exists())
    }

    @Test fun `missing backup differs from original integrity unproven`() {
        val fixture = fixture(backup = true)
        assertTrue(fixture.backup.delete())
        val report = inspect(fixture)
        assertEquals(OriginalBackupState.MISSING, report.files.first().backupState)
        assertEquals(LegacyAttribution.CONSISTENT_CLAIM, report.attribution)
    }

    @Test fun `identical claims cannot elect a profile`() {
        val fixture = fixture()
        addProfile(fixture, "profile-b")
        val report = inspect(fixture)
        assertEquals(LegacyAttribution.CONFLICTING, report.attribution)
        assertTrue(report.files.isEmpty())
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.CONFLICTING_CLAIMS })
    }

    @Test fun `retired unmapped profile namespace prevents complete participant coverage`() {
        val fixture = fixture()
        File(fixture.external, "state/profiles/deleted-profile").mkdirs()
        val report = inspect(fixture)
        assertFalse(report.participantCoverageComplete)
        assertEquals(LegacyAttribution.INSUFFICIENT, report.attribution)
        assertTrue(report.files.isEmpty())
    }

    @Test fun `retained internal profile is not omitted after logical deletion`() {
        val fixture = fixture()
        File(fixture.internal, "profiles/retired/mods").mkdirs()
        assertFalse(inspect(fixture).participantCoverageComplete)
    }

    @Test fun `missing profile inventory is distinct from an empty inventory`() {
        val fixture = fixture()
        assertTrue(fixture.profilesFile.delete())
        val missing = inspect(fixture)
        assertEquals(DeploymentEvidenceState.MISSING, missing.metadata.single { it.path == fixture.profilesFile.path }.state)
        fixture.profilesFile.writeText("[]")
        val empty = inspect(fixture)
        assertEquals(DeploymentEvidenceState.VALID, empty.metadata.single { it.path == fixture.profilesFile.path }.state)
        assertFalse(empty.participantCoverageComplete) // Retained profile state was not erased.
    }

    @Test fun `no claim with existing game files does not become a fresh destination`() {
        val fixture = fixture()
        fixture.profilesFile.writeText("[]")
        fixture.metadata.deleteRecursively()
        val report = inspect(fixture)
        assertTrue(report.participantCoverageComplete)
        assertEquals(LegacyAttribution.NO_CLAIM, report.attribution)
        assertTrue(report.files.isEmpty())
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.UNKNOWN_CONTENT && it.path == "settings.ini" })
    }

    @Test fun `unfinished journal never supplies completed attribution`() {
        for (status in listOf(DeploymentJournalStatus.STARTED, DeploymentJournalStatus.FAILED, DeploymentJournalStatus.REVIEWED)) {
            val fixture = fixture()
            fixture.editJournal {
                put("status", status.name); remove("resultSummary")
                if (status == DeploymentJournalStatus.STARTED) remove("completedAtEpochMillis")
            }
            val report = inspect(fixture)
            assertEquals(status.name, LegacyAttribution.INSUFFICIENT, report.attribution)
            assertTrue(report.findings.any { it.requirement == DestinationRequirement.UNFINISHED_OPERATION })
            assertTrue(report.files.isEmpty())
        }
    }

    @Test fun `v1 unknown and corrupt journals retain different metadata results`() {
        val fixture = fixture()
        val original = fixture.journal.readText()
        fixture.editJournal { put("schemaVersion", 1); remove("dataTarget"); remove("rootTarget") }
        assertEquals(DeploymentEvidenceState.INCOMPLETE, inspect(fixture).metadata.single { it.path == fixture.journal.path }.state)
        fixture.journal.writeText(original)
        fixture.editJournal { put("schemaVersion", 999) }
        assertEquals(DeploymentEvidenceState.UNSUPPORTED, inspect(fixture).metadata.single { it.path == fixture.journal.path }.state)
        fixture.journal.writeText(" ")
        assertEquals(DeploymentEvidenceState.INVALID, inspect(fixture).metadata.single { it.path == fixture.journal.path }.state)
    }

    @Test fun `foreign backup pointer is never opened and cannot supply file authority`() {
        val fixture = fixture(backup = true)
        val foreign = File(temporary.root, "foreign").apply { writeText("never adopt") }
        fixture.editManifest { put("backupFilePath", foreign.path) }
        val before = snapshot()
        val report = inspect(fixture)
        assertEquals(LegacyAttribution.INSUFFICIENT, report.attribution)
        assertTrue(report.files.isEmpty())
        assertEquals(before, snapshot())
    }

    @Test fun `target file symlink is not followed`() {
        val fixture = fixture()
        val foreign = File(temporary.root, "foreign").apply { writeText("private") }
        fixture.dataFile.delete()
        Files.createSymbolicLink(fixture.dataFile.toPath(), foreign.toPath())
        val report = inspect(fixture)
        assertNotEquals(DestinationCheckCompletion.COMPLETE, report.completion)
        assertTrue(report.files.none { it.observedHash == hash("private") })
        assertEquals("private", foreign.readText())
    }

    @Test fun `backup symlink is rejected without relabeling current bytes as original`() {
        val fixture = fixture(backup = true)
        val foreign = File(temporary.root, "foreign").apply { writeText("private") }
        fixture.backup.delete()
        Files.createSymbolicLink(fixture.backup.toPath(), foreign.toPath())
        val report = inspect(fixture)
        assertEquals(LegacyAttribution.INSUFFICIENT, report.attribution)
        assertTrue(report.files.isEmpty())
    }

    @Test fun `source archive and backup overlap are rejected before payload inspection`() {
        val fixture = fixture()
        val report = DeploymentService.verifyLegacyDestination(fixture.internal, fixture.external, fixture.destination,
            protectedDirectories = listOf(fixture.gameRoot), operations = ReadOnlyOperations()) { true }
        assertEquals(DestinationCheckCompletion.INCOMPLETE, report.completion)
        assertTrue(report.files.isEmpty())
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.TARGET_SCOPE })
    }

    @Test fun `Root manifest cannot claim a path inside Data`() {
        val fixture = fixture()
        DeploymentManifestRepository(fixture.rootManifest).save(listOf(DeploymentRecord("Data/settings.ini", "mod", "/historical/inert", "Mod", hash("saved"))))
        val report = inspect(fixture)
        assertEquals(DestinationCheckCompletion.INCOMPLETE, report.completion)
        assertFalse(report.currentDataInventoryComplete)
    }

    @Test fun `extra historical manifest prevents a supplied current scope hiding old evidence`() {
        val fixture = fixture()
        File(fixture.metadata, "deployment_manifest_old_target.json").writeText("[]")
        val report = inspect(fixture)
        assertFalse(report.participantCoverageComplete)
        assertTrue(report.files.isEmpty())
    }

    @Test fun `global deployment records cannot vanish behind profile records`() {
        val fixture = fixture()
        File(fixture.external, "state/deployment_manifest.json").writeText("[]")
        assertFalse(inspect(fixture).participantCoverageComplete)
    }

    @Test fun `new namespace during metadata reads invalidates captured coverage`() {
        val fixture = fixture()
        var journalReads = 0
        val operations = ReadOnlyOperations { file ->
            if (file == fixture.journal && ++journalReads == 2) File(fixture.external, "state/profiles/appeared").mkdirs()
        }
        val report = inspect(fixture, operations = operations)
        assertEquals(DestinationCheckCompletion.STALE, report.completion)
        assertFalse(report.participantCoverageComplete)
    }

    @Test fun `changed payload after initial hashing is detected by final byte recheck`() {
        val fixture = fixture()
        var journalReads = 0
        val operations = ReadOnlyOperations { file ->
            if (file == fixture.journal && ++journalReads == 4) fixture.dataFile.writeText("raced")
        }
        assertEquals(DestinationCheckCompletion.STALE, inspect(fixture, operations = operations).completion)
    }

    @Test fun `missing metadata that appears at recheck is stale not fresh`() {
        val fixture = fixture()
        var configReads = 0
        val baseline = File(fixture.metadata, fixture.dataManifest.name.replace("deployment_manifest", "data_baseline"))
        val operations = ReadOnlyOperations { file ->
            if (file == fixture.config && ++configReads == 4) baseline.writeText("{}")
        }
        assertEquals(DestinationCheckCompletion.STALE, inspect(fixture, operations = operations).completion)
    }

    @Test fun `cancellation and stale context never retain complete status`() {
        val fixture = fixture()
        val before = snapshot()
        val cancelled = inspect(fixture, signal = InstallCancellationSignal { throw InstallCancelledException() })
        assertEquals(DestinationCheckCompletion.CANCELLED, cancelled.completion)
        assertFalse(cancelled.participantCoverageComplete)
        val stale = DeploymentService.verifyLegacyDestination(fixture.internal, fixture.external, fixture.destination) { false }
        assertEquals(DestinationCheckCompletion.STALE, stale.completion)
        assertEquals(before, snapshot())
    }

    @Test fun `entry byte depth and hash limits terminate explicitly without truncating success`() {
        for (limit in listOf(DestinationVerificationLimits(entries = 1), DestinationVerificationLimits(namespaceBytes = 1), DestinationVerificationLimits(hashBytes = 1))) {
            val fixture = fixture()
            val before = snapshot()
            val report = inspect(fixture, limits = limit)
            assertEquals(DestinationCheckCompletion.INCOMPLETE, report.completion)
            assertTrue(report.findings.any { it.requirement == DestinationRequirement.WORK_LIMIT })
            assertFalse(report.currentDataInventoryComplete)
            assertEquals(before, snapshot())
        }
        val fixture = fixture()
        File(fixture.dataFile.parentFile, "one/two/three.ini").apply { parentFile!!.mkdirs(); writeText("x") }
        assertTrue(inspect(fixture, limits = DestinationVerificationLimits(depth = 1)).findings.any { it.requirement == DestinationRequirement.WORK_LIMIT })
    }

    @Test fun `unreadable metadata is not missing history`() {
        val fixture = fixture()
        val report = inspect(fixture, operations = ReadOnlyOperations { if (it == fixture.journal) throw IOException("injected read failure") })
        assertEquals(DeploymentEvidenceState.UNREADABLE, report.metadata.single { it.path == fixture.journal.path }.state)
        assertFalse(report.participantCoverageComplete)
    }

    @Test fun `destination half binding is not silently repaired`() {
        val fixture = fixture()
        val paths = ProfileStoragePaths(fixture.internal, { null }, { "fallout_nv" })
        val binding = paths.getDeploymentRoleBindingFile(TargetStorageMode.PHYSICAL, fixture.destination.dataDirectory)
        binding.parentFile!!.mkdirs(); binding.writeText("{}")
        val before = snapshot()
        assertEquals(DestinationCheckCompletion.INCOMPLETE, inspect(fixture).completion)
        assertEquals(before, snapshot())
    }

    @Test fun `case and Unicode collisions are rejected without publishing a complete inventory`() {
        for ((first, second) in listOf("Same.ini" to "same.ini", "caf\u00e9.ini" to "cafe\u0301.ini")) {
            val fixture = fixture()
            File(fixture.dataFile.parentFile, first).writeText("a")
            File(fixture.dataFile.parentFile, second).writeText("b")
            val report = inspect(fixture)
            assertEquals(DestinationCheckCompletion.INCOMPLETE, report.completion)
            assertFalse(report.currentDataInventoryComplete)
        }
    }

    @Test fun `simulated destinations stay in their managed namespace without physical fallback`() {
        val fixture = fixture(simulated = true)
        val report = inspect(fixture)
        assertEquals(DestinationCheckCompletion.COMPLETE, report.completion)
        assertEquals(LegacyAttribution.CONSISTENT_CLAIM, report.attribution)
        assertFalse(report.findings.any { it.requirement == DestinationRequirement.PHYSICAL_IDENTITY_UNQUALIFIED })
        val outside = fixture.destination.copy(dataDirectory = File(temporary.root, "Data").path, rootDirectory = File(temporary.root, "GameRoot").path)
        assertEquals(DestinationCheckCompletion.INCOMPLETE,
            DeploymentService.verifyLegacyDestination(fixture.internal, fixture.external, outside) { true }.completion)
    }

    @Test fun `cross game claims of the same physical root cannot elect an owner`() {
        val fixture = fixture()
        val profiles = JSONArray(fixture.profilesFile.readText()).put(profile("profile-b", "ttw"))
        fixture.profilesFile.writeText(profiles.toString())
        makeProfile(fixture.internal, fixture.external, fixture.gameRoot, fixture.destination.copy(gameId = "ttw"), "profile-b", false)
        assertEquals(LegacyAttribution.CONFLICTING, inspect(fixture).attribution)
    }

    @Test fun `unreferenced retained backup namespaces are not ignored`() {
        val fixture = fixture()
        val unknown = File(fixture.metadata, "deployment_backups/old-target/data/settings.ini")
        unknown.parentFile!!.mkdirs(); unknown.writeText("retained")
        val before = snapshot()
        assertFalse(inspect(fixture).participantCoverageComplete)
        assertEquals(before, snapshot())
    }

    @Test fun `extra backup files cannot disappear behind matching current manifest`() {
        val fixture = fixture(backup = true)
        File(fixture.backup.parentFile, "unrecorded.ini").writeText("retained")
        assertFalse(inspect(fixture).participantCoverageComplete)
    }

    @Test fun `whole hash work at exact boundary completes and one fewer byte does not`() {
        val fixture = fixture()
        // Both roles, initial read and final read: (saved=5 + root=4) * 2.
        assertEquals(DestinationCheckCompletion.COMPLETE, inspect(fixture, limits = DestinationVerificationLimits(hashBytes = 18)).completion)
        val limited = inspect(fixture, limits = DestinationVerificationLimits(hashBytes = 17))
        assertEquals(DestinationCheckCompletion.INCOMPLETE, limited.completion)
        assertTrue(limited.findings.any { it.requirement == DestinationRequirement.WORK_LIMIT })
    }

    @Test fun `namespace entries at exact boundary complete and one fewer does not`() {
        val fixture = fixture()
        // One profile child, two state children, four profile records and two Data files,
        // enumerated initially and once more at final validation. Marker probes are separate.
        assertEquals(DestinationCheckCompletion.COMPLETE, inspect(fixture, limits = DestinationVerificationLimits(entries = 18)).completion)
        val limited = inspect(fixture, limits = DestinationVerificationLimits(entries = 17))
        assertEquals(DestinationCheckCompletion.INCOMPLETE, limited.completion)
        assertTrue(limited.findings.any { it.requirement == DestinationRequirement.WORK_LIMIT })
    }

    @Test fun `new empty directory case collision cannot hide without a file row`() {
        val fixture = fixture()
        File(fixture.dataFile.parentFile, "Empty").mkdirs()
        File(fixture.dataFile.parentFile, "empty").mkdirs()
        assertFalse(inspect(fixture).currentDataInventoryComplete)
    }

    @Test fun `completed result count must agree with both saved manifests`() {
        val fixture = fixture()
        fixture.editJournal { getJSONObject("resultSummary").put("finalRecordCount", 99) }
        val report = inspect(fixture)
        assertEquals(LegacyAttribution.INSUFFICIENT, report.attribution)
        assertTrue(report.files.isEmpty())
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.HISTORICAL_EVIDENCE })
    }

    @Test fun `valid empty manifests remain distinct from absent manifests`() {
        val fixture = fixture()
        fixture.dataManifest.writeText("[]"); fixture.rootManifest.writeText("[]")
        fixture.editJournal { getJSONObject("resultSummary").put("finalRecordCount", 0) }
        val empty = inspect(fixture)
        assertEquals(LegacyAttribution.CONSISTENT_CLAIM, empty.attribution)
        assertEquals(DeploymentEvidenceState.VALID_EMPTY, empty.historicalEvidence.single().dataManifest.state)
        fixture.dataManifest.delete()
        val absent = inspect(fixture)
        assertEquals(LegacyAttribution.INSUFFICIENT, absent.attribution)
        assertEquals(DeploymentEvidenceState.MISSING, absent.historicalEvidence.single().dataManifest.state)
    }

    @Test fun `unknown global configuration and copied payload namespace cannot be omitted`() {
        val fixture = fixture()
        File(fixture.external, "state/game_deployment_configs.json").writeText("[]")
        assertFalse(inspect(fixture).participantCoverageComplete)
        File(fixture.external, "state/game_deployment_configs.json").delete()
        File(fixture.internal, "mods").mkdirs()
        assertFalse(inspect(fixture).participantCoverageComplete)
    }

    @Test fun `a differently cased old deployment record is still retained evidence`() {
        val fixture = fixture()
        File(fixture.metadata, "Deployment_manifest_old.json").writeText("[]")
        assertFalse(inspect(fixture).participantCoverageComplete)
    }

    @Test fun `an aliased historical claim cannot evade participant coverage`() {
        val fixture = fixture()
        val alias = File(fixture.gameRoot.parentFile, "alias")
        Files.createSymbolicLink(alias.toPath(), fixture.gameRoot.toPath())
        fixture.editJournal {
            getJSONObject("dataTarget").put("target", File(alias, "Data").path)
            getJSONObject("rootTarget").put("target", alias.path)
        }
        assertFalse(inspect(fixture).participantCoverageComplete)
    }

    @Test fun `different game already associated with destination cannot be overwritten`() {
        val fixture = fixture()
        val paths = ProfileStoragePaths(fixture.internal, { null }, { "ttw" })
        val foreign = fixture.destination.copy(gameId = "ttw")
        paths.getDeploymentTargetJournalFile(foreign.mode, foreign.rootDirectory).parentFile!!.mkdirs()
        paths.getDeploymentRoleBindingFile(foreign.mode, foreign.dataDirectory).parentFile!!.mkdirs()
        val storage = DeploymentJournalRepository(paths.getDeploymentTargetJournalFile(foreign.mode, foreign.rootDirectory))
            .stagedTargetStorage(paths, foreign, availableBytes = { Long.MAX_VALUE })
        storage.registerAssociation("fixture-registration") { true }
        val before = snapshot()
        val report = inspect(fixture)
        assertEquals(DestinationCheckCompletion.INCOMPLETE, report.completion)
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.CONFLICTING_CLAIMS })
        assertEquals(before, snapshot())
    }

    @Test fun `one shot cancellation inside strict reader is latched despite reader error handling`() {
        val fixture = fixture()
        var cancelled = false
        val operations = ReadOnlyOperations {
            if (!cancelled) { cancelled = true; throw InstallCancelledException() }
        }
        val before = snapshot()
        val report = inspect(fixture, operations = operations)
        assertEquals(DestinationCheckCompletion.CANCELLED, report.completion)
        assertFalse(report.participantCoverageComplete)
        assertEquals(before, snapshot())
    }

    @Test fun `oversized metadata terminates as a work limit before parsing`() {
        val fixture = fixture()
        fixture.profilesFile.outputStream().use { output ->
            val block = ByteArray(1024) { ' '.code.toByte() }
            repeat(DeploymentEvidenceRead.MAX_RECORD_BYTES / block.size) { output.write(block) }
            output.write(' '.code)
        }
        val report = inspect(fixture)
        assertEquals(DestinationCheckCompletion.INCOMPLETE, report.completion)
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.WORK_LIMIT })
        assertFalse(report.currentDataInventoryComplete)
    }

    @Test fun `uppercase legacy hash remains valid evidence without rewriting it`() {
        val fixture = fixture()
        fixture.editManifest { put("hash", hash("saved").uppercase(java.util.Locale.ROOT)) }
        val before = snapshot()
        val report = inspect(fixture)
        assertEquals(DestinationFileState.MATCHING, report.files.first().state)
        assertEquals(hash("saved").uppercase(java.util.Locale.ROOT), report.files.first().expectedHash)
        assertEquals(before, snapshot())
    }

    @Test fun `wrapped critical binding read retains the precise work limit reason`() {
        val fixture = fixture()
        val paths = ProfileStoragePaths(fixture.internal, { null }, { "fallout_nv" })
        val binding = paths.getDeploymentRoleBindingFile(TargetStorageMode.PHYSICAL, fixture.destination.dataDirectory)
        binding.parentFile!!.mkdirs()
        binding.writeBytes(ByteArray(TargetJournalCodec.BINDING_BYTES + 1) { ' '.code.toByte() })
        val before = snapshot()
        val report = inspect(fixture)
        assertEquals(DestinationCheckCompletion.INCOMPLETE, report.completion)
        assertTrue(report.findings.any { it.requirement == DestinationRequirement.WORK_LIMIT })
        assertEquals(before, snapshot())
    }

    private fun inspect(fixture: Fixture, operations: CriticalMetadataFileOperations = ReadOnlyOperations(),
                        signal: InstallCancellationSignal = InstallCancellationSignal.NONE,
                        limits: DestinationVerificationLimits = DestinationVerificationLimits()) =
        DeploymentService.verifyLegacyDestination(fixture.internal, fixture.external, fixture.destination,
            signal = signal, limits = limits, operations = operations) { true }

    private class ReadOnlyOperations(val beforeRead: (File) -> Unit = {}) : CriticalMetadataFileOperations {
        override fun read(file: File): ByteArray = error("Unbounded read")
        override fun readBounded(file: File, maxBytes: Int): ByteArray {
            beforeRead(file)
            return SystemCriticalMetadataFileOperations.readBounded(file, maxBytes)
        }
        override fun writeAndSync(file: File, bytes: ByteArray): Unit = error("Verifier wrote")
        override fun promote(source: File, target: File): Unit = error("Verifier promoted")
        override fun syncDirectory(directory: File): Unit = error("Verifier synced")
    }

    private data class Fixture(val internal: File, val external: File, val gameRoot: File, val metadata: File,
                               val destination: TargetDestinationIdentity, val dataManifest: File, val rootManifest: File,
                               val config: File, val journal: File, val backup: File) {
        val dataFile get() = File(destination.dataDirectory, "settings.ini")
        val rootFile get() = File(destination.rootDirectory, "root.ini")
        val profilesFile get() = File(external, "state/profiles.json")
        fun editManifest(edit: JSONObject.() -> Unit) {
            val array = JSONArray(dataManifest.readText()); array.getJSONObject(0).edit(); dataManifest.writeText(array.toString())
        }
        fun editJournal(edit: JSONObject.() -> Unit) { journal.writeText(JSONObject(journal.readText()).apply(edit).toString()) }
    }

    private fun fixture(backup: Boolean = false, simulated: Boolean = false): Fixture {
        val base = temporary.newFolder()
        val internal = File(base, "internal").apply { mkdirs() }
        val external = File(base, "external").apply { mkdirs() }
        val root = if (simulated) File(external, "deploy_target/profiles/profile-a/fallout_nv/GameRoot") else File(base, "game")
        root.mkdirs()
        val dataRoot = if (simulated) File(root.parentFile, "Data") else File(root, "Data")
        dataRoot.mkdirs()
        File(root, "falloutnv.exe").writeText("marker")
        File(dataRoot, "falloutnv.esm").writeText("marker")
        File(dataRoot, "settings.ini").writeText("saved")
        File(root, "root.ini").writeText("root")
        val destination = TargetDestinationIdentity(if (simulated) TargetStorageMode.SIMULATED else TargetStorageMode.PHYSICAL,
            "fallout_nv", dataRoot.path, root.path)
        File(external, "state").mkdirs()
        File(external, "state/profiles.json").writeText(JSONArray().put(profile("profile-a")).toString())
        return makeProfile(internal, external, root, destination, "profile-a", backup)
    }

    private fun addProfile(fixture: Fixture, id: String) {
        val profiles = JSONArray(fixture.profilesFile.readText()).put(profile(id))
        fixture.profilesFile.writeText(profiles.toString())
        makeProfile(fixture.internal, fixture.external, fixture.gameRoot, fixture.destination, id, false)
    }

    private fun makeProfile(internal: File, external: File, root: File, destination: TargetDestinationIdentity, id: String, backup: Boolean): Fixture {
        val metadata = File(external, "state/profiles/$id").apply { mkdirs() }
        val gameId = destination.gameId
        fun scope(role: GameTargetType): LegacyTargetEvidenceScope {
            val mode = if (destination.mode == TargetStorageMode.SIMULATED) {
                if (role == GameTargetType.DATA) "simulated" else "root_simulated"
            } else if (role == GameTargetType.DATA) "real_path" else "root_real_path"
            val target = File(destination.directory(role))
            val identity = DeploymentTargetIdentity(gameId, mode, target.path)
            val suffix = "${gameId}_${mode}_${hash(identity.stableKey()).take(16)}"
            val manifest = File(metadata, "${if (role == GameTargetType.DATA) "deployment_manifest" else "deployment_manifest_root"}_$suffix.json")
            return LegacyTargetEvidenceScope(identity, role, manifest,
                File(metadata, "deployment_backups/$suffix/${if (role == GameTargetType.DATA) "data" else "root"}"),
                if (role == GameTargetType.DATA) File(metadata, "data_baseline_$suffix.json") else null)
        }
        val data = scope(GameTargetType.DATA); val gameRoot = scope(GameTargetType.GAME_ROOT)
        val backupFile = File(data.backupDirectory, "settings.ini")
        if (backup) { backupFile.parentFile!!.mkdirs(); backupFile.writeText("original") }
        DeploymentManifestRepository(data.manifestFile).save(listOf(DeploymentRecord("settings.ini", "mod", "/unavailable/historical/source", "Mod",
            hash("saved"), backup, if (backup) backupFile.path else null, if (backup) 1L else null)))
        DeploymentManifestRepository(gameRoot.manifestFile).save(listOf(DeploymentRecord("root.ini", "mod", "/unavailable/historical/root", "Mod", hash("root"))))
        val config = File(metadata, "game_deployment_configs.json")
        GameDeploymentConfigRepository(config).save(listOf(GameDeploymentConfig(gameId, "Fixture", destination.dataDirectory,
            destination.mode == TargetStorageMode.PHYSICAL, root.path)))
        fun state(target: LegacyTargetEvidenceScope) = DeploymentJournalTargetState(target.targetType.name, gameId, target.identity.mode,
            target.identity.target, target.identity.stableKey(), target.manifestFile.path, target.baselineFile?.path, target.backupDirectory.path)
        val journal = File(metadata, "deployment_journal_${gameId}.json")
        val started = DeploymentJournalRecord(operationId = "fixture", gameId = gameId, profileId = id,
            status = DeploymentJournalStatus.STARTED, startedAtEpochMillis = 1, completedAtEpochMillis = null,
            planSummary = DeploymentJournalPlanSummary(0, 0, 0, 0, 0, true, 0, 0), resultSummary = null, failureMessage = null,
            dataTarget = state(data), rootTarget = state(gameRoot))
        DeploymentJournalRepository(journal).apply {
            saveStarted(started); markCompleted(started, DeploymentJournalResultSummary(0, 0, 0, 0, 0, 0, 2))
        }
        return Fixture(internal, external, root, metadata, destination, data.manifestFile, gameRoot.manifestFile, config, journal, backupFile)
    }

    private fun profile(id: String, gameId: String = "fallout_nv") = JSONObject().put("profileId", id).put("profileName", id).put("gameId", gameId).put("gameDisplayName", "Fixture")
    private fun hash(text: String): String = hash(text.toByteArray(Charsets.UTF_8))
    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun snapshot(): Map<String, String> = temporary.root.walkTopDown().associate { file ->
        file.relativeTo(temporary.root).path to when {
            Files.isSymbolicLink(file.toPath()) -> "link:${Files.readSymbolicLink(file.toPath())}"
            file.isDirectory -> "directory"
            else -> hash(file.readBytes())
        }
    }
}
