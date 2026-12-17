package mirujam.mirusync.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "source_scans",
    indices = [Index(name = "source_scans_scope", value = ["task_key", "source_id"])]
)
internal data class SourceScanEntity(
    @PrimaryKey @ColumnInfo(name = "scan_id") val scanId: String,
    @ColumnInfo(name = "task_key") val taskKey: String,
    @ColumnInfo(name = "source_id") val sourceId: String,
    val uri: String,
    val alias: String,
    val status: String,
    val reason: String?
)

@Entity(
    tableName = "scan_entries",
    primaryKeys = ["scan_id", "path"],
    foreignKeys = [ForeignKey(
        entity = SourceScanEntity::class,
        parentColumns = ["scan_id"],
        childColumns = ["scan_id"],
        onDelete = ForeignKey.CASCADE
    )]
)
internal data class ScanEntryEntity(
    @ColumnInfo(name = "scan_id") val scanId: String,
    val path: String,
    @ColumnInfo(name = "document_id") val documentId: String,
    val uri: String,
    val directory: Boolean,
    val size: Long?,
    val modified: Long?
)
