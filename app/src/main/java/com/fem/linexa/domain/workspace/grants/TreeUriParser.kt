package com.fem.linexa.domain.workspace.grants

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Why a tree URI was rejected. None of these carry the raw URI. */
enum class TreeUriError {
    BLANK,
    TOO_LONG,
    NOT_CONTENT,
    MISSING_AUTHORITY,
    INVALID_AUTHORITY,
    NOT_A_TREE,
    UNEXPECTED_SEGMENTS,
    MISSING_DOCUMENT_ID,
    MALFORMED_ESCAPE,
    INVALID_UTF8,
    CONTROL_CHARACTER,
    QUERY_OR_FRAGMENT
}

sealed interface TreeUriParseResult {
    data class Valid(
        val identity: TreeIdentity,
        val canonicalUri: String
    ) : TreeUriParseResult

    data class Invalid(val error: TreeUriError) : TreeUriParseResult
}

/**
 * Parses `content://<authority>/tree/<document-id>` without any Android type.
 *
 * The parser exists because `java.net.URI.getPath()` decodes `%2F` and would
 * split one opaque SAF document id into two path segments. This parser splits
 * the **raw** path first and then percent-decodes each segment, so an encoded
 * slash remains part of the single document id.
 *
 * The canonical form is rebuilt from the decoded authority and document id, so
 * two encodings of the same tree compare equal through [TreeIdentity]. The
 * original string is still retained by the caller for the persisted record.
 */
object TreeUriParser {

    fun parse(raw: String): TreeUriParseResult {
        if (raw.isBlank()) return TreeUriParseResult.Invalid(TreeUriError.BLANK)
        if (raw.toByteArray(StandardCharsets.UTF_8).size > GrantLimits.MAX_TREE_URI_BYTES) {
            return TreeUriParseResult.Invalid(TreeUriError.TOO_LONG)
        }

        val uri = try {
            URI(raw)
        } catch (_: URISyntaxException) {
            return TreeUriParseResult.Invalid(
                if (raw.contains('%')) TreeUriError.MALFORMED_ESCAPE else TreeUriError.NOT_CONTENT
            )
        }

        if (!uri.scheme.equals("content", ignoreCase = true)) {
            return TreeUriParseResult.Invalid(TreeUriError.NOT_CONTENT)
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            return TreeUriParseResult.Invalid(TreeUriError.QUERY_OR_FRAGMENT)
        }

        val authority = uri.rawAuthority ?: return TreeUriParseResult.Invalid(TreeUriError.MISSING_AUTHORITY)
        if (authority.isBlank()) return TreeUriParseResult.Invalid(TreeUriError.MISSING_AUTHORITY)
        if (!isValidAuthority(authority)) {
            return TreeUriParseResult.Invalid(TreeUriError.INVALID_AUTHORITY)
        }

        val rawPath = uri.rawPath ?: return TreeUriParseResult.Invalid(TreeUriError.NOT_A_TREE)
        if (!rawPath.startsWith('/')) {
            return TreeUriParseResult.Invalid(TreeUriError.NOT_A_TREE)
        }

        // Split BEFORE decoding: %2F belongs to the document id, not the path.
        val segments = rawPath.substring(1).split('/')
        if (segments.size != 2) {
            return TreeUriParseResult.Invalid(
                if (segments.firstOrNull() == "tree") {
                    TreeUriError.UNEXPECTED_SEGMENTS
                } else {
                    TreeUriError.NOT_A_TREE
                }
            )
        }
        if (segments[0] != "tree") {
            return TreeUriParseResult.Invalid(TreeUriError.NOT_A_TREE)
        }
        if (segments[1].isEmpty()) {
            return TreeUriParseResult.Invalid(TreeUriError.MISSING_DOCUMENT_ID)
        }

        val documentId = percentDecode(segments[1])
            ?: return TreeUriParseResult.Invalid(TreeUriError.MALFORMED_ESCAPE)
        if (documentId.isBlank()) {
            return TreeUriParseResult.Invalid(TreeUriError.MISSING_DOCUMENT_ID)
        }
        if (documentId.toByteArray(StandardCharsets.UTF_8).size > GrantLimits.MAX_DOCUMENT_ID_BYTES) {
            return TreeUriParseResult.Invalid(TreeUriError.TOO_LONG)
        }
        if (documentId.any { it.isISOControl() } || authority.any { it.isISOControl() }) {
            return TreeUriParseResult.Invalid(TreeUriError.CONTROL_CHARACTER)
        }

        val identity = TreeIdentity(authority = authority, documentId = documentId)
        return TreeUriParseResult.Valid(
            identity = identity,
            canonicalUri = "content://$authority/tree/${percentEncode(documentId)}"
        )
    }

    private fun isValidAuthority(authority: String): Boolean {
        if (authority.isEmpty() || authority.length > 255) return false
        return authority.none { char ->
            char <= ' ' || char == '/' || char == '@' || char == ':' ||
                char == '?' || char == '#' || char == '%'
        }
    }

    /**
     * UTF-8 percent decoding with strict malformed-input handling.
     *
     * `+` stays a literal plus: this is a URI path, not form data.
     */
    private fun percentDecode(segment: String): String? {
        val bytes = ByteArrayOutputStream(segment.length)
        var index = 0
        while (index < segment.length) {
            val char = segment[index]
            if (char == '%') {
                if (index + 2 >= segment.length) return null
                val high = hexValue(segment[index + 1])
                val low = hexValue(segment[index + 2])
                if (high < 0 || low < 0) return null
                bytes.write((high shl 4) or low)
                index += 3
            } else {
                val codePoint = segment.codePointAt(index)
                bytes.write(String(Character.toChars(codePoint)).toByteArray(StandardCharsets.UTF_8))
                index += Character.charCount(codePoint)
            }
        }

        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun percentEncode(value: String): String {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        val out = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val unsigned = byte.toInt() and 0xFF
            val char = unsigned.toChar()
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                char == '-' || char == '.' || char == '_' || char == '~'
            ) {
                out.append(char)
            } else {
                out.append('%')
                out.append(HEX[unsigned ushr 4])
                out.append(HEX[unsigned and 0x0F])
            }
        }
        return out.toString()
    }

    private fun hexValue(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
    }

    private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
}
