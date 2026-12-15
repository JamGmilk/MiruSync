package mirujam.mirusync

import mirujam.mirusync.domain.ScannedFile
import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.RemoteFile
import mirujam.mirusync.domain.SyncedRecord
import mirujam.mirusync.domain.SyncPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlannerTest {
    @Test
    fun firstRunUploadsLocalFilesAndIgnoresRemoteOnlyFiles() {
        val plan = SyncPlanner.plan(
            scannedFiles = listOf(file("Photos/a.jpg")),
            scanComplete = true,
            previousRecords = emptyList(),
            remoteFiles = listOf(RemoteFile("manual.txt", 4))
        )

        assertEquals(listOf("Photos/a.jpg" to PlannedAction.UPLOAD), actions(plan))
        assertTrue(plan.scanComplete)
    }

    @Test
    fun unchangedKnownFileIsSkipped() {
        val plan = SyncPlanner.plan(
            listOf(file("a.bin", size = 12, modified = 100)), true,
            listOf(record("a.bin", 12, 100)), listOf(RemoteFile("a.bin", 12))
        )

        assertEquals(listOf("a.bin" to PlannedAction.SKIP), actions(plan))
    }

    @Test
    fun changedFileAndMissingRemoteFileAreUploaded() {
        val plan = SyncPlanner.plan(
            listOf(file("changed.jpg", 20, 200), file("missing.zip", 5, 50)), true,
            listOf(record("changed.jpg", 10, 100), record("missing.zip", 5, 50)),
            listOf(RemoteFile("changed.jpg", 10))
        )

        assertEquals(
            listOf("changed.jpg" to PlannedAction.UPLOAD, "missing.zip" to PlannedAction.UPLOAD),
            actions(plan)
        )
    }

    @Test
    fun deletionIsQuarantinedOnlyAfterCompleteAvailableScan() {
        val previous = listOf(record("gone.txt", 8, 10))
        val remote = listOf(RemoteFile("gone.txt", 8))

        val complete = SyncPlanner.plan(emptyList(), true, previous, remote)
        val incomplete = SyncPlanner.plan(emptyList(), false, previous, remote)
        val unavailable = SyncPlanner.plan(emptyList(), true, previous, remote, sourceAvailable = false)

        assertEquals(listOf("gone.txt" to PlannedAction.QUARANTINE), actions(complete))
        assertTrue(complete.scanComplete)
        assertTrue(incomplete.operations.isEmpty())
        assertFalse(incomplete.scanComplete)
        assertTrue(unavailable.operations.isEmpty())
        assertFalse(unavailable.scanComplete)
    }

    @Test
    fun remoteMismatchAndUnownedSameNameAreConflicts() {
        val plan = SyncPlanner.plan(
            listOf(file("owned.txt", 8, 10), file("unowned.txt", 3, 10)), true,
            listOf(record("owned.txt", 8, 10)),
            listOf(RemoteFile("owned.txt", 99), RemoteFile("unowned.txt", 3))
        )

        assertEquals(
            listOf("owned.txt" to PlannedAction.CONFLICT, "unowned.txt" to PlannedAction.CONFLICT),
            actions(plan)
        )
    }

    @Test
    fun invalidPathAndLocalCaseCollisionPreventDeletion() {
        val plan = SyncPlanner.plan(
            listOf(file("../escape"), file("Dir/A.txt"), file("Dir/a.txt")), true,
            listOf(record("old.txt", 1, 1)), listOf(RemoteFile("old.txt", 1))
        )

        assertFalse(plan.scanComplete)
        assertTrue(plan.operations.none { it.action == PlannedAction.QUARANTINE })
        assertEquals(2, plan.operations.count { it.action == PlannedAction.CONFLICT })
        assertTrue(plan.operations.any { it.relativePath == "../escape" && it.action == PlannedAction.SKIP })
    }

    @Test
    fun remoteCaseCollisionIsReportedAndBlocksDeletion() {
        val plan = SyncPlanner.plan(
            emptyList(), true, listOf(record("gone.txt", 1, 1)),
            listOf(RemoteFile("Folder/A.txt", 1), RemoteFile("folder/a.TXT", 1), RemoteFile("gone.txt", 1))
        )

        assertFalse(plan.scanComplete)
        assertTrue(plan.operations.any { it.relativePath == "Folder/A.txt" && it.action == PlannedAction.CONFLICT })
        assertTrue(plan.operations.none { it.action == PlannedAction.QUARANTINE })
    }

    @Test
    fun normalizeRejectsTraversalAndAcceptsNestedUnicodePaths() {
        assertEquals("照片/旅行.zip", SyncPlanner.normalize("照片\\旅行.zip"))
        assertEquals(null, SyncPlanner.normalize("a/../b"))
        assertEquals(null, SyncPlanner.normalize("/absolute"))
        assertEquals(null, SyncPlanner.normalize("a//b"))
        assertEquals(null, SyncPlanner.normalize("a:b"))
    }

    private fun file(path: String, size: Long? = 1, modified: Long? = 1) = ScannedFile(path, size, modified)
    private fun record(path: String, size: Long?, modified: Long?) = SyncedRecord(path, size, modified, "verified-hash")
    private fun actions(plan: mirujam.mirusync.domain.SyncPlan) = plan.operations.map { it.relativePath to it.action }
}