package com.fem.linexa.domain.workspace.grants

import java.util.UUID

internal object GrantFixtures {

    const val AUTHORITY = "com.android.externalstorage.documents"
    const val OTHER_AUTHORITY = "com.example.other.documents"

    fun identity(
        documentId: String = "primary:Linexa",
        authority: String = AUTHORITY
    ): TreeIdentity = TreeIdentity(authority, documentId)

    fun treeUri(
        documentId: String = "primary:Linexa",
        authority: String = AUTHORITY
    ): String = "content://$authority/tree/${encodeDocumentId(documentId)}"

    fun grant(
        id: String = UUID.randomUUID().toString(),
        documentId: String = "primary:Linexa",
        authority: String = AUTHORITY,
        displayName: String = "Linexa",
        guestSlug: String = "grant-" + id.take(8).lowercase(),
        state: GrantState = GrantState.PENDING,
        mirrorBytes: Long = 0L,
        pendingChangeCount: Int = 0,
        conflictCount: Int = 0,
        createdAtEpochMs: Long = 1L,
        lastErrorCode: String? = null
    ): FolderGrant = FolderGrant(
        id = id,
        treeUri = treeUri(documentId, authority),
        treeAuthority = authority,
        treeDocumentId = documentId,
        displayName = displayName,
        guestSlug = guestSlug,
        createdAtEpochMs = createdAtEpochMs,
        state = state,
        lastErrorCode = lastErrorCode,
        mirrorBytes = mirrorBytes,
        pendingChangeCount = pendingChangeCount,
        conflictCount = conflictCount
    )

    fun path(
        documentId: String = "primary:Linexa",
        authority: String = AUTHORITY,
        documentIds: List<String>
    ): ProviderDocumentPath = ProviderDocumentPath.of(identity(documentId, authority), documentIds)
        ?: error("test path is not valid")

    fun encodeDocumentId(documentId: String): String =
        documentId
            .replace("%", "%25")
            .replace("/", "%2F")
            .replace(":", "%3A")
            .replace(" ", "%20")
}
