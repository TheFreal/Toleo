package de.freal.toleo.backup

import de.freal.toleo.db.AnnotationEntity
import de.freal.toleo.db.PositionEntity

/*
 * How a backup's reading state goes into a library that may hold newer state, from this phone or, after a
 * sync, from the cloud. What is newer stays. Each function returns the row to write, or null for none.
 *
 * [synced] means the cloud's state for the book has just been fetched: a row the cloud once had but that
 * isn't here now was deleted since the backup, and stays deleted. Local-only books pass false.
 */

internal fun mergePosition(backup: PositionEntity, existing: PositionEntity?, synced: Boolean, localOnly: Boolean): PositionEntity? {
    val push = !localOnly && backup.tolinoPosition != null
    return when {
        existing == null -> if (synced) backup.copy(serverId = null, itemRevision = null, dirty = push) else backup
        backup.modified > existing.modified ->
            backup.copy(serverId = existing.serverId, itemRevision = existing.itemRevision, dirty = push)
        // The cloud knows the page but not Toleo's precise place on it.
        existing.locatorJson == null && existing.tolinoPosition != null && existing.tolinoPosition == backup.tolinoPosition ->
            existing.copy(locatorJson = backup.locatorJson)
        else -> null
    }
}

internal fun mergeAnnotation(backup: AnnotationEntity, existing: AnnotationEntity?, synced: Boolean): AnnotationEntity? = when {
    backup.deleted -> null
    existing == null -> backup.takeUnless { synced && it.serverId != null }
    existing.deleted || existing.dirty -> null
    // An edit made before the backup that never reached the cloud.
    backup.dirty && backup.modified > existing.modified ->
        backup.copy(id = existing.id, serverId = existing.serverId, itemRevision = existing.itemRevision)
    // Fetched from the cloud into a new row, without the colour, which only the phone knew.
    existing.id != backup.id && existing.color != backup.color -> existing.copy(color = backup.color)
    else -> null
}
