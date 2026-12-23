package com.fem.linexa.service.commands

import org.yaml.snakeyaml.Yaml

/**
 * Shape parser for the built-in Quick Commands catalog
 * (`assets/commands/quick_commands.yaml`) — YAML text into
 * [QuickCommandsCatalogParser.Result].
 *
 * ## Failure semantics (catalog requirement 16)
 *
 * The file is project-owned, so *structural* garbage — not YAML, no
 * `linexa_quick_commands` mapping, an unsupported schema version — fails the whole
 * load loudly ([QuickCommandsCatalogParser.Result.Invalid]) and the UI renders
 * without built-ins rather than crashing. But an individual malformed NODE is
 * a local defect, and one broken entry must not take 99 good entries with it:
 * a node that fails any shape or semantic rule is **skipped
 * deterministically** (first failure wins, siblings survive) and the reason
 * is recorded in [QuickCommandsCatalogParser.Result.Parsed.issues] for the loader to
 * log.
 *
 * ## Schema versions
 *
 * v1 is the original strict shape and keeps its exact behavior and messages.
 * v2 additionally accepts the application-only `meta`, `prerequisites`,
 * `data_paths` and `variants` keys (see the YAML header). An older build sees
 * a v2 file as unsupported and fails soft (no built-ins, no crash), so v2 is
 * additive rather than a migration.
 *
 * Semantic rules live here too (mirroring the RootFsMetadataParser/
 * Validator split would mean a second walk over the same tree for checks
 * that are trivially local): type/field coherence, duplicate ids, empty
 * commands, unknown fields, unsupported distribution keys, malformed version
 * selectors. The rules ARE the validator — see the class kdoc on each
 * `reject*` helper for why each check exists.
 *
 * Pure and JVM-testable: bytes in, result out, no Android.
 */
object QuickCommandsCatalogParser {

    private const val ROOT_KEY = "linexa_quick_commands"
    private const val KEY_SCHEMA_VERSION = "schema_version"
    private const val KEY_DISTRIBUTIONS = "distributions"
    private const val KEY_DEFAULT = "default"
    private const val KEY_VERSIONS = "versions"
    private const val KEY_CATEGORIES = "categories"
    private const val KEY_PATCHES = "patches"
    private const val KEY_ID = "id"
    private const val KEY_TYPE = "type"
    private const val KEY_NAME = "name"
    private const val KEY_DESCRIPTION = "description"
    private const val KEY_CHILDREN = "children"
    private const val KEY_COMMAND = "command"
    private const val KEY_ACTION = "action"
    private const val KEY_AS_ROOT = "as_root"
    private const val KEY_ICON = "icon"

    // Schema v2 application-only keys.
    private const val KEY_META = "meta"
    private const val KEY_PREREQUISITES = "prerequisites"
    private const val KEY_DATA_PATHS = "data_paths"
    private const val KEY_VARIANTS = "variants"

    private const val KEY_KIND = "kind"
    private const val KEY_PUBLISHER = "publisher"
    private const val KEY_HOMEPAGE = "homepage"
    private const val KEY_CATEGORY_TAGS = "category_tags"
    private const val KEY_REQUIRES = "requires"
    private const val KEY_LIBC = "libc"
    private const val KEY_ARCH = "arch"
    private const val KEY_SIZE_ESTIMATE_MB = "size_estimate_mb"
    private const val KEY_LICENSE = "license"

    private const val KEY_VARIANT_INSTALL = "install"
    private const val KEY_VARIANT_REMOVE = "remove"
    private const val KEY_VARIANT_UPDATE = "update"
    private const val KEY_VARIANT_LAUNCH = "launch"

    private val V2_APPLICATION_KEYS = arrayOf(KEY_META, KEY_PREREQUISITES, KEY_DATA_PATHS, KEY_VARIANTS)

    /** Metadata field caps: a defective file cannot bloat the parsed model. */
    private const val MAX_META_TEXT = 256
    private const val MAX_TAGS = 16
    private const val MAX_PREREQUISITES = 32
    private const val MAX_PREREQUISITE_CHARS = 80
    private const val MAX_DATA_PATHS = 16
    private const val MAX_DATA_PATH_CHARS = 256
    private const val MAX_VARIANTS = 4

    /**
     * Guest architectures a schema-v2 `meta.arch` may claim. The app ships only
     * `arm64-v8a` (/D-01), so any other claim is a catalog defect that
     * would advertise an install this build cannot support.
     */
    private val SUPPORTED_ARCH_TOKENS = setOf("aarch64")

    /** Caps so a defective file cannot bloat memory or the UI. */
    const val MAX_BYTES: Int = 512 * 1024
    const val MAX_NODES = 500
    const val MAX_NAME_CHARS = 80
    const val MAX_DESCRIPTION_CHARS = 200
    const val MAX_COMMAND_CHARS = 512
    const val MAX_ID_CHARS = 64

    /** A safe identifier token: the id keys run state and must never carry shell/struct meaning. */
    private val SAFE_ID = Regex("[a-z0-9][a-z0-9._-]{0,${MAX_ID_CHARS - 1}}")

    /** A version selector: quoted string, printable, no whitespace or structural characters. */
    private val SAFE_SELECTOR = Regex("[A-Za-z0-9.+_-]{1,32}")

    sealed interface Result {
        /**
         * The catalog parsed (possibly with per-node [issues] — those nodes
         * were skipped). [policyFindings] are install-policy diagnostics:
         * in [InstallPolicyMode.LENIENT] they are warnings and the command is
         * kept; in [InstallPolicyMode.STRICT] the offending command/node was
         * skipped and the reason is also in [issues].
         */
        data class Parsed(
            val catalog: QuickCommandsCatalog,
            val issues: List<String> = emptyList(),
            val policyFindings: List<InstallPolicyFinding> = emptyList()
        ) : Result

        /** The file is unusable as a whole; [reason] names the first structural defect. */
        data class Invalid(val reason: String) : Result
    }

    fun parse(
        bytes: ByteArray,
        installPolicyMode: InstallPolicyMode = InstallPolicyMode.LENIENT
    ): Result {
        if (bytes.isEmpty()) return Result.Invalid("catalog is empty")
        if (bytes.size > MAX_BYTES) return Result.Invalid("catalog exceeds $MAX_BYTES bytes")

        val root = try {
            Yaml().load<Any?>(bytes.inputStream().buffered())
        } catch (e: Exception) {
            return Result.Invalid("not valid YAML: ${e.message}")
        }
        if (root !is Map<*, *>) return Result.Invalid("top level must be a mapping")

        val block = root[ROOT_KEY] as? Map<*, *>
            ?: return Result.Invalid("missing '$ROOT_KEY' mapping")
        rejectUnknownKeys(
            block, ROOT_KEY, KEY_SCHEMA_VERSION, KEY_DISTRIBUTIONS
        )?.let { return Result.Invalid(it) }

        val schemaVersion = (block[KEY_SCHEMA_VERSION] as? Long)?.toInt()
            ?: (block[KEY_SCHEMA_VERSION] as? Int)
            ?: return Result.Invalid("missing or non-integer '$ROOT_KEY.$KEY_SCHEMA_VERSION'")
        if (schemaVersion !in QuickCommandsCatalog.SUPPORTED_SCHEMA_VERSIONS) {
            return Result.Invalid(
                "unsupported $ROOT_KEY.$KEY_SCHEMA_VERSION $schemaVersion " +
                    "(this build understands " +
                    QuickCommandsCatalog.SUPPORTED_SCHEMA_VERSIONS.sorted().joinToString(", ") + ")"
            )
        }

        val distributionsBlock = block[KEY_DISTRIBUTIONS] as? Map<*, *>
            ?: return Result.Invalid("missing '$ROOT_KEY.$KEY_DISTRIBUTIONS' mapping")

        val issues = mutableListOf<String>()
        val policyFindings = mutableListOf<InstallPolicyFinding>()
        val distributions = linkedMapOf<String, QuickCommandsDistribution>()

        for ((key, value) in distributionsBlock) {
            val distroKey = key as? String
            if (distroKey == null) {
                issues += "distributions: non-string key skipped"
                continue
            }
            val normalized = distroKey.trim().lowercase()
            if (normalized !in QuickCommandsCatalog.KNOWN_DISTRIBUTION_KEYS) {
                // Unsupported distribution keys are detected and DROPPED, never
                // resolved: a typo'd key must not silently alias to a real
                // branch, and an unknown future key must not crash this build.
                issues += "distributions.$distroKey: unsupported distribution key — skipped"
                continue
            }
            val distroBlock = value as? Map<*, *>
            if (distroBlock == null) {
                issues += "distributions.$distroKey: must be a mapping — skipped"
                continue
            }
            val unknownDistroKey = rejectUnknownKeys(
                distroBlock, "distributions.$distroKey", KEY_DEFAULT, KEY_VERSIONS
            )
            if (unknownDistroKey != null) {
                issues += "distributions.$distroKey: $unknownDistroKey — skipped"
                continue
            }

            // `default:` is a mapping carrying `categories:` (and only that key).
            val defaultBlock = distroBlock[KEY_DEFAULT] as? Map<*, *>
            if (defaultBlock == null) {
                issues += "distributions.$distroKey: '$KEY_DEFAULT' must be a mapping — branch skipped"
                continue
            }
            val unknownDefaultKey = rejectUnknownKeys(
                defaultBlock, "distributions.$distroKey.$KEY_DEFAULT", KEY_CATEGORIES
            )
            if (unknownDefaultKey != null) {
                issues += "distributions.$distroKey.$KEY_DEFAULT: $unknownDefaultKey — branch skipped"
                continue
            }
            val defaultCategories = parseCategoryList(
                defaultBlock[KEY_CATEGORIES], "distributions.$distroKey.$KEY_DEFAULT.$KEY_CATEGORIES", issues,
                schemaVersion, installPolicyMode, policyFindings
            )
            val versions = parseVersionRules(
                distroBlock[KEY_VERSIONS], "distributions.$distroKey.$KEY_VERSIONS", issues, schemaVersion,
                installPolicyMode, policyFindings
            )

            distributions[normalized] = QuickCommandsDistribution(
                key = normalized,
                default = QuickCommandsBranch(categories = defaultCategories),
                versions = versions
            )
        }

        if (distributions.isEmpty()) {
            return Result.Invalid("no usable distribution branch in '$ROOT_KEY.$KEY_DISTRIBUTIONS'")
        }

        return Result.Parsed(
            QuickCommandsCatalog(schemaVersion = schemaVersion, distributions = distributions),
            issues = issues,
            policyFindings = policyFindings
        )
    }

    // ── versions ────────────────────────────────────────────────────────

    private fun parseVersionRules(
        value: Any?,
        where: String,
        issues: MutableList<String>,
        schemaVersion: Int,
        installPolicyMode: InstallPolicyMode,
        policyFindings: MutableList<InstallPolicyFinding>
    ): Map<String, QuickCommandsVersionRule> {
        if (value == null) return emptyMap()
        val block = value as? Map<*, *> ?: run {
            issues += "$where: must be a mapping of selector → rule — ignored"
            return emptyMap()
        }
        val out = linkedMapOf<String, QuickCommandsVersionRule>()
        for ((key, ruleValue) in block) {
            val selector = key as? String
            if (selector == null || !SAFE_SELECTOR.matches(selector.trim())) {
                issues += "$where.${key}: malformed version selector — skipped"
                continue
            }
            val normalizedSelector = selector.trim()
            if (normalizedSelector in out) {
                issues += "$where.$normalizedSelector: duplicate selector — first rule wins"
                continue
            }
            val ruleBlock = ruleValue as? Map<*, *>
            if (ruleBlock == null) {
                issues += "$where.$normalizedSelector: rule must be a mapping — skipped"
                continue
            }
            val unknownRuleKey = rejectUnknownKeys(ruleBlock, "$where.$normalizedSelector", KEY_PATCHES, KEY_CATEGORIES)
            if (unknownRuleKey != null) {
                issues += "$where.$normalizedSelector: $unknownRuleKey — skipped"
                continue
            }
            val patches = parsePatches(
                ruleBlock[KEY_PATCHES], "$where.$normalizedSelector.$KEY_PATCHES", issues,
                installPolicyMode, policyFindings
            )
            val categories = parseCategoryList(
                ruleBlock[KEY_CATEGORIES], "$where.$normalizedSelector.$KEY_CATEGORIES", issues, schemaVersion,
                installPolicyMode, policyFindings
            )
            out[normalizedSelector] = QuickCommandsVersionRule(
                selector = normalizedSelector,
                patches = patches,
                categories = categories
            )
        }
        return out
    }

    private fun parsePatches(
        value: Any?,
        where: String,
        issues: MutableList<String>,
        installPolicyMode: InstallPolicyMode,
        policyFindings: MutableList<InstallPolicyFinding>
    ): List<QuickCommandPatch> {
        if (value == null) return emptyList()
        val list = value as? List<*> ?: run {
            issues += "$where: must be a list of patch mappings — ignored"
            return emptyList()
        }
        val out = mutableListOf<QuickCommandPatch>()
        list.forEachIndexed { index, entry ->
            val block = entry as? Map<*, *> ?: run {
                issues += "$where[$index]: must be a mapping — skipped"
                return@forEachIndexed
            }
            rejectUnknownKeys(block, "$where[$index]", KEY_ID, KEY_NAME, KEY_DESCRIPTION, KEY_COMMAND)?.let {
                issues += "$where[$index]: $it — skipped"
                return@forEachIndexed
            }
            val id = text(block[KEY_ID], MAX_ID_CHARS)
            if (id == null || !SAFE_ID.matches(id)) {
                issues += "$where[$index]: patch needs a valid '$KEY_ID' — skipped"
                return@forEachIndexed
            }
            val name = text(block[KEY_NAME], MAX_NAME_CHARS)
            val description = text(block[KEY_DESCRIPTION], MAX_DESCRIPTION_CHARS)
            val command = commandText(block[KEY_COMMAND], "$where[$index]", issues)
            if (name == null && description == null && command == null) {
                issues += "$where[$index]: patch changes nothing — skipped"
                return@forEachIndexed
            }
            if (command != null) {
                val findings = InstallCommandPolicy.inspect(command, "$where[$index].$KEY_COMMAND")
                policyFindings += findings
                if (installPolicyMode == InstallPolicyMode.STRICT && findings.isNotEmpty()) {
                    issues += "$where[$index]: install-policy violation(s) " +
                        findings.map { it.violation.name }.distinct().sorted().joinToString(", ") +
                        " — patch skipped (strict)"
                    return@forEachIndexed
                }
            }
            out += QuickCommandPatch(id = id, name = name, description = description, command = command)
        }
        return out
    }

    // ── nodes ───────────────────────────────────────────────────────────

    /** Parses a `categories:` list; a null/absent value is a normal empty branch. */
    private fun parseCategoryList(
        value: Any?,
        where: String,
        issues: MutableList<String>,
        schemaVersion: Int,
        installPolicyMode: InstallPolicyMode,
        policyFindings: MutableList<InstallPolicyFinding>
    ): List<QuickCommandNode> {
        if (value == null) return emptyList()
        val list = value as? List<*> ?: run {
            issues += "$where: must be a list of node mappings — ignored"
            return emptyList()
        }
        val ids = HashSet<String>()
        val out = mutableListOf<QuickCommandNode>()
        for ((index, entry) in list.withIndex()) {
            if (out.size >= MAX_NODES) break
            val node = parseNode(
                entry, "$where[$index]", depth = 0, ids = ids, issues = issues,
                schemaVersion = schemaVersion, installPolicyMode = installPolicyMode,
                policyFindings = policyFindings
            ) ?: continue
            out += node
        }
        return out
    }

    /**
     * One node, or null when it violates any rule (recorded in [issues] and
     * deterministically skipped — the siblings survive). [ids] carries the
     * sibling ids already seen at EVERY level of this branch, so duplicate
     * ids are detected across the whole tree (the id keys run state).
     */
    private fun parseNode(
        entry: Any?,
        where: String,
        depth: Int,
        ids: MutableSet<String>,
        issues: MutableList<String>,
        schemaVersion: Int,
        installPolicyMode: InstallPolicyMode,
        policyFindings: MutableList<InstallPolicyFinding>
    ): QuickCommandNode? {
        val block = entry as? Map<*, *> ?: run {
            issues += "$where: must be a mapping — skipped"
            return null
        }
        if (depth > MAX_DEPTH) {
            issues += "$where: deeper than $MAX_DEPTH levels — skipped"
            return null
        }
        val isV2 = schemaVersion >= QuickCommandsCatalog.LATEST_SCHEMA_VERSION
        val baseKeys = arrayOf(
            KEY_ID, KEY_TYPE, KEY_NAME, KEY_DESCRIPTION,
            KEY_CHILDREN, KEY_COMMAND, KEY_ACTION, KEY_AS_ROOT, KEY_ICON
        )
        val supportedKeys = if (isV2) baseKeys + V2_APPLICATION_KEYS else baseKeys
        rejectUnknownKeys(block, where, *supportedKeys)?.let {
            issues += "$where: $it — skipped"
            return null
        }

        val id = text(block[KEY_ID], MAX_ID_CHARS)
        if (id == null || !SAFE_ID.matches(id)) {
            issues += "$where: missing or unsafe '$KEY_ID' — skipped"
            return null
        }
        if (!ids.add(id)) {
            issues += "$where: duplicate id '$id' — skipped"
            return null
        }
        val name = text(block[KEY_NAME], MAX_NAME_CHARS)
        if (name == null) {
            issues += "$where.$id: missing '$KEY_NAME' — skipped"
            return null
        }
        val type = QuickNodeType.fromYaml(text(block[KEY_TYPE], 20))
        if (type == null) {
            issues += "$where.$id: missing or unknown '$KEY_TYPE' — skipped"
            return null
        }
        val description = text(block[KEY_DESCRIPTION], MAX_DESCRIPTION_CHARS)
        val icon = text(block[KEY_ICON], 32)

        when (type) {
            QuickNodeType.ACTION -> {
                if (rejectApplicationOnlyKeys(block, type, where, id, issues, isV2)) return null
                val asRoot = (block[KEY_AS_ROOT] as? Boolean) ?: false
                if (block.containsKey(KEY_AS_ROOT) && block[KEY_AS_ROOT] !is Boolean) {
                    issues += "$where.$id: '$KEY_AS_ROOT' must be a boolean — skipped"
                    return null
                }
                if (block.containsKey(KEY_CHILDREN)) {
                    issues += "$where.$id: an action must not declare '${KEY_CHILDREN}' — skipped"
                    return null
                }
                val command = if (block.containsKey(KEY_COMMAND)) {
                    commandText(block[KEY_COMMAND], "$where.$id", issues)
                } else {
                    null
                }
                if (command == null && !asRoot) {
                    // One report per node: a malformed command value was already
                    // recorded by commandText; only a MISSING key reports here.
                    if (!block.containsKey(KEY_COMMAND)) {
                        issues += "$where.$id: an executable action needs a non-empty '$KEY_COMMAND' — skipped"
                    }
                    return null
                }
                val actionKind = if (block.containsKey(KEY_ACTION)) {
                    QuickActionKind.fromYaml(text(block[KEY_ACTION], 20)) ?: run {
                        issues += "$where.$id: unknown '$KEY_ACTION' tag — skipped"
                        return null
                    }
                } else {
                    null
                }
                // inspect every executable catalog command. Lenient mode
                // records findings and keeps the command; strict mode skips it.
                if (command != null) {
                    val findings = InstallCommandPolicy.inspect(command, "$where.$id.$KEY_COMMAND")
                    policyFindings += findings
                    if (installPolicyMode == InstallPolicyMode.STRICT && findings.isNotEmpty()) {
                        issues += "$where.$id: install-policy violation(s) " +
                            findings.map { it.violation.name }.distinct().sorted().joinToString(", ") +
                            " — action skipped (strict)"
                        return null
                    }
                }
                return QuickCommandNode(
                    id = id,
                    name = name,
                    type = type,
                    description = description,
                    children = emptyList(),
                    command = command,
                    actionKind = actionKind,
                    asRoot = asRoot,
                    icon = icon
                )
            }

            QuickNodeType.CATEGORY, QuickNodeType.GROUP -> {
                if (rejectApplicationOnlyKeys(block, type, where, id, issues, isV2)) return null
                if (block.containsKey(KEY_COMMAND)) {
                    // A navigational node that also executes is exactly the
                    // ambiguity this schema exists to remove.
                    issues += "$where.$id: a ${type.name.lowercase()} must not declare '${KEY_COMMAND}' — skipped"
                    return null
                }
                if (block.containsKey(KEY_ACTION)) {
                    issues += "$where.$id: a ${type.name.lowercase()} must not declare '${KEY_ACTION}' — skipped"
                    return null
                }
                if (block.containsKey(KEY_AS_ROOT)) {
                    issues += "$where.$id: a ${type.name.lowercase()} must not declare '${KEY_AS_ROOT}' — skipped"
                    return null
                }
                val childrenBlock = block[KEY_CHILDREN]
                if (childrenBlock == null) {
                    issues += "$where.$id: a ${type.name.lowercase()} needs '${KEY_CHILDREN}' — skipped"
                    return null
                }
                val childrenList = childrenBlock as? List<*> ?: run {
                    issues += "$where.$id: '${KEY_CHILDREN}' must be a list — skipped"
                    return null
                }
                if (childrenList.isEmpty()) {
                    issues += "$where.$id: '${KEY_CHILDREN}' must not be empty — drop the node instead"
                    return null
                }
                val children = mutableListOf<QuickCommandNode>()
                childrenList.forEachIndexed { childIndex, child ->
                    if (children.size >= MAX_NODES) return@forEachIndexed
                    parseNode(
                        child, "$where.$id.$KEY_CHILDREN[$childIndex]", depth + 1, ids, issues,
                        schemaVersion = schemaVersion, installPolicyMode = installPolicyMode,
                        policyFindings = policyFindings
                    )?.let { children += it }
                }
                if (children.isEmpty()) {
                    issues += "$where.$id: no usable children — skipped"
                    return null
                }
                return QuickCommandNode(
                    id = id,
                    name = name,
                    type = type,
                    description = description,
                    children = children,
                    icon = icon
                )
            }

            QuickNodeType.APPLICATION -> {
                if (block.containsKey(KEY_COMMAND)) {
                    issues += "$where.$id: an application must not declare '${KEY_COMMAND}' — skipped"
                    return null
                }
                if (block.containsKey(KEY_ACTION)) {
                    issues += "$where.$id: an application must not declare '${KEY_ACTION}' — skipped"
                    return null
                }
                if (block.containsKey(KEY_AS_ROOT)) {
                    issues += "$where.$id: an application must not declare '${KEY_AS_ROOT}' — skipped"
                    return null
                }

                val metaField = if (isV2) {
                    parseMeta(block[KEY_META], "$where.$id.$KEY_META", issues)
                } else {
                    ParsedField<QuickCommandMeta>(null, valid = true)
                }
                if (!metaField.valid) return null
                val prerequisitesField = if (isV2) {
                    parsePrerequisites(block[KEY_PREREQUISITES], "$where.$id.$KEY_PREREQUISITES", issues)
                } else {
                    ParsedField<List<String>>(emptyList(), valid = true)
                }
                if (!prerequisitesField.valid) return null
                val dataPathsField = if (isV2) {
                    parseDataPaths(block[KEY_DATA_PATHS], "$where.$id.$KEY_DATA_PATHS", issues)
                } else {
                    ParsedField<List<String>>(emptyList(), valid = true)
                }
                if (!dataPathsField.valid) return null
                val variantsField = if (isV2) {
                    parseVariants(block[KEY_VARIANTS], "$where.$id.$KEY_VARIANTS", issues)
                } else {
                    ParsedField<Map<String, QuickCommandVariant>>(emptyMap(), valid = true)
                }
                if (!variantsField.valid) return null
                val variants = variantsField.value.orEmpty()
                // variants carry install/update downloads. A finding in
                // any variant rejects the whole application in strict mode:
                // dropping one variant could fall back to another manager's
                // command, which is the wrong-command bug this schema prevents.
                val variantFindings = variants.flatMap { (manager, variant) ->
                    listOf(
                        KEY_VARIANT_INSTALL to variant.install,
                        KEY_VARIANT_REMOVE to variant.remove,
                        KEY_VARIANT_UPDATE to variant.update,
                        KEY_VARIANT_LAUNCH to variant.launch
                    ).mapNotNull { (key, command) ->
                        command?.let {
                            InstallCommandPolicy.inspect(it, "$where.$id.$KEY_VARIANTS.$manager.$key")
                        }
                    }.flatten()
                }
                policyFindings += variantFindings
                if (installPolicyMode == InstallPolicyMode.STRICT && variantFindings.isNotEmpty()) {
                    issues += "$where.$id: install-policy violation(s) " +
                        variantFindings.map { it.violation.name }.distinct().sorted().joinToString(", ") +
                        " in variants — application skipped (strict)"
                    return null
                }

                val childrenBlock = block[KEY_CHILDREN]
                val children = mutableListOf<QuickCommandNode>()
                if (childrenBlock != null) {
                    val childrenList = childrenBlock as? List<*> ?: run {
                        issues += "$where.$id: '${KEY_CHILDREN}' must be a list — skipped"
                        return null
                    }
                    if (childrenList.isEmpty() && variants.isEmpty()) {
                        issues += "$where.$id: '${KEY_CHILDREN}' must not be empty — drop the node instead"
                        return null
                    }
                    childrenList.forEachIndexed { childIndex, child ->
                        if (children.size >= MAX_NODES) return@forEachIndexed
                        parseNode(
                            child, "$where.$id.$KEY_CHILDREN[$childIndex]", depth + 1, ids, issues,
                            schemaVersion = schemaVersion, installPolicyMode = installPolicyMode,
                            policyFindings = policyFindings
                        )?.let { children += it }
                    }
                    if (children.isEmpty() && variants.isEmpty()) {
                        issues += "$where.$id: no usable children — skipped"
                        return null
                    }
                } else if (variants.isEmpty()) {
                    val message = if (isV2) {
                        "an application needs '$KEY_CHILDREN' or '$KEY_VARIANTS'"
                    } else {
                        "a application needs '$KEY_CHILDREN'"
                    }
                    issues += "$where.$id: $message — skipped"
                    return null
                }

                // one action kind per application. A second `remove`
                // (the old wine "wipe data" entry) makes the launcher silently
                // pick the first and turns the menu into a coin flip. Reject
                // the application instead of shipping ambiguous actions.
                // v1 is a frozen compatibility surface: its historical tree
                // must keep resolving exactly as before, so the rule is v2.
                if (isV2) {
                    val duplicateKinds = children
                        .mapNotNull { it.actionKind }
                        .groupingBy { it }
                        .eachCount()
                        .filterValues { it > 1 }
                    if (duplicateKinds.isNotEmpty()) {
                        val tags = duplicateKinds.keys.sortedBy { it.yaml }.joinToString(", ") { it.yaml }
                        issues += "$where.$id: duplicate action kind(s) $tags — application skipped"
                        return null
                    }
                }

                return QuickCommandNode(
                    id = id,
                    name = name,
                    type = type,
                    description = description,
                    children = children,
                    icon = icon,
                    meta = metaField.value,
                    prerequisites = prerequisitesField.value.orEmpty(),
                    dataPaths = dataPathsField.value.orEmpty(),
                    variants = variants
                )
            }
        }
    }

    /**
     * Schema-v2 application-only fields on an action/category/group are a
     * catalog defect: reject the node with a specific reason instead of the
     * generic unknown-key message. In v1 these keys are unknown already.
     */
    private fun rejectApplicationOnlyKeys(
        block: Map<*, *>,
        type: QuickNodeType,
        where: String,
        id: String,
        issues: MutableList<String>,
        isV2: Boolean
    ): Boolean {
        if (!isV2) return false
        val article = if (type == QuickNodeType.ACTION || type == QuickNodeType.APPLICATION) {
            "an"
        } else {
            "a"
        }
        for (key in V2_APPLICATION_KEYS) {
            if (block.containsKey(key)) {
                issues += "$where.$id: $article ${type.name.lowercase()} must not declare '$key' — skipped"
                return true
            }
        }
        return false
    }

    // ── schema-v2 application fields ─────────────────────────────────────

    /**
     * A parsed optional field. [valid] false means the YAML for this field was
     * malformed (the reason is already in `issues`); the application node is
     * then skipped as a whole, never silently degraded to a partial variant.
     */
    private data class ParsedField<T>(val value: T?, val valid: Boolean)

    /**
     * Parses an application's `meta:` mapping. Every key is optional; absent
     * and explicit `null` mean "the catalog did not state it". Unknown keys or
     * values outside the closed vocabularies reject the whole application, so
     * the UI never has to guess what an unknown `kind`/`requires` token means.
     */
    private fun parseMeta(
        value: Any?,
        where: String,
        issues: MutableList<String>
    ): ParsedField<QuickCommandMeta> {
        if (value == null) return ParsedField(null, valid = true)
        val block = value as? Map<*, *> ?: run {
            issues += "$where: must be a mapping — skipped"
            return ParsedField(null, valid = false)
        }
        rejectUnknownKeys(
            block, where, KEY_KIND, KEY_PUBLISHER, KEY_HOMEPAGE, KEY_CATEGORY_TAGS,
            KEY_REQUIRES, KEY_LIBC, KEY_ARCH, KEY_SIZE_ESTIMATE_MB, KEY_LICENSE
        )?.let {
            issues += "$where: $it — skipped"
            return ParsedField(null, valid = false)
        }

        val kind = metaEnum(block, KEY_KIND, where, issues) { QuickAppKind.fromYaml(it) }
        if (!kind.valid) return ParsedField(null, valid = false)
        val publisher = metaText(block, KEY_PUBLISHER, where, issues)
        if (!publisher.valid) return ParsedField(null, valid = false)
        val homepage = metaText(block, KEY_HOMEPAGE, where, issues)
        if (!homepage.valid) return ParsedField(null, valid = false)
        val license = metaText(block, KEY_LICENSE, where, issues)
        if (!license.valid) return ParsedField(null, valid = false)

        val tags = stringList(
            block[KEY_CATEGORY_TAGS], "$where.$KEY_CATEGORY_TAGS", KEY_CATEGORY_TAGS,
            issues, MAX_TAGS, MAX_META_TEXT
        )
        if (!tags.valid) return ParsedField(null, valid = false)
        val requires = enumList(
            block[KEY_REQUIRES], "$where.$KEY_REQUIRES", KEY_REQUIRES, issues
        ) { QuickAppRequirement.fromYaml(it) }
        if (!requires.valid) return ParsedField(null, valid = false)
        val libc = enumList(
            block[KEY_LIBC], "$where.$KEY_LIBC", KEY_LIBC, issues
        ) { QuickLibc.fromYaml(it) }
        if (!libc.valid) return ParsedField(null, valid = false)
        val arch = stringList(
            block[KEY_ARCH], "$where.$KEY_ARCH", KEY_ARCH, issues, MAX_TAGS, MAX_META_TEXT
        )
        if (!arch.valid) return ParsedField(null, valid = false)
        val unsupportedArch = arch.value.orEmpty().firstOrNull {
            it.lowercase() !in SUPPORTED_ARCH_TOKENS
        }
        if (unsupportedArch != null) {
            issues += "$where.$KEY_ARCH: unsupported architecture '$unsupportedArch' " +
                "(this build supports ${SUPPORTED_ARCH_TOKENS.sorted().joinToString(", ")}) — skipped"
            return ParsedField(null, valid = false)
        }
        val size = sizeEstimate(block, where, issues)
        if (!size.valid) return ParsedField(null, valid = false)

        return ParsedField(
            QuickCommandMeta(
                kind = kind.value,
                publisher = publisher.value,
                homepage = homepage.value,
                categoryTags = tags.value.orEmpty(),
                requires = requires.value.orEmpty(),
                libc = libc.value.orEmpty(),
                arch = arch.value.orEmpty().map { it.lowercase() },
                sizeEstimateMb = size.value,
                license = license.value
            ),
            valid = true
        )
    }

    /** A non-blank, single-line metadata scalar; explicit null means absent. */
    private fun metaText(
        block: Map<*, *>,
        key: String,
        where: String,
        issues: MutableList<String>
    ): ParsedField<String> {
        if (!block.containsKey(key) || block[key] == null) return ParsedField(null, valid = true)
        val raw = block[key]
        if (raw !is String) {
            issues += "$where.$key: must be a string — skipped"
            return ParsedField(null, valid = false)
        }
        if (raw.any { it.isISOControl() }) {
            issues += "$where.$key: contains control characters — skipped"
            return ParsedField(null, valid = false)
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            issues += "$where.$key: must not be blank — skipped"
            return ParsedField(null, valid = false)
        }
        if (trimmed.length > MAX_META_TEXT) {
            issues += "$where.$key: exceeds $MAX_META_TEXT characters — skipped"
            return ParsedField(null, valid = false)
        }
        return ParsedField(trimmed, valid = true)
    }

    /** A closed-vocabulary metadata scalar (kind). */
    private fun <T> metaEnum(
        block: Map<*, *>,
        key: String,
        where: String,
        issues: MutableList<String>,
        parse: (String?) -> T?
    ): ParsedField<T> {
        if (!block.containsKey(key) || block[key] == null) return ParsedField(null, valid = true)
        val raw = block[key]
        if (raw !is String) {
            issues += "$where.$key: must be a string — skipped"
            return ParsedField(null, valid = false)
        }
        val parsed = parse(raw) ?: run {
            issues += "$where.$key: unknown value '${raw.trim()}' — skipped"
            return ParsedField(null, valid = false)
        }
        return ParsedField(parsed, valid = true)
    }

    /**
     * A list of non-blank, single-line strings with per-entry caps. Duplicate
     * entries are rejected (they would only make the UI show the same fact
     * twice). `null` is an absent list, never an empty string entry.
     */
    private fun stringList(
        value: Any?,
        where: String,
        label: String,
        issues: MutableList<String>,
        maxItems: Int,
        maxChars: Int
    ): ParsedField<List<String>> {
        if (value == null) return ParsedField(emptyList(), valid = true)
        val list = value as? List<*> ?: run {
            issues += "$where: '$label' must be a list of strings — skipped"
            return ParsedField(null, valid = false)
        }
        if (list.size > maxItems) {
            issues += "$where: '$label' exceeds $maxItems entries — skipped"
            return ParsedField(null, valid = false)
        }
        val out = mutableListOf<String>()
        for ((index, entry) in list.withIndex()) {
            val raw = entry as? String ?: run {
                issues += "$where[$index]: '$label' entries must be strings — skipped"
                return ParsedField(null, valid = false)
            }
            if (raw.any { it.isISOControl() }) {
                issues += "$where[$index]: '$label' entry contains control characters — skipped"
                return ParsedField(null, valid = false)
            }
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                issues += "$where[$index]: '$label' entry is blank — skipped"
                return ParsedField(null, valid = false)
            }
            if (trimmed.length > maxChars) {
                issues += "$where[$index]: '$label' entry exceeds $maxChars characters — skipped"
                return ParsedField(null, valid = false)
            }
            if (trimmed in out) {
                issues += "$where[$index]: duplicate '$label' entry '$trimmed' — skipped"
                return ParsedField(null, valid = false)
            }
            out += trimmed
        }
        return ParsedField(out, valid = true)
    }

    /** A list of closed-vocabulary values (`requires`, `libc`). */
    private fun <T> enumList(
        value: Any?,
        where: String,
        label: String,
        issues: MutableList<String>,
        parse: (String?) -> T?
    ): ParsedField<List<T>> {
        if (value == null) return ParsedField(emptyList(), valid = true)
        val list = value as? List<*> ?: run {
            issues += "$where: '$label' must be a list of strings — skipped"
            return ParsedField(null, valid = false)
        }
        if (list.size > MAX_TAGS) {
            issues += "$where: '$label' exceeds $MAX_TAGS entries — skipped"
            return ParsedField(null, valid = false)
        }
        val out = mutableListOf<T>()
        for ((index, entry) in list.withIndex()) {
            val raw = entry as? String ?: run {
                issues += "$where[$index]: '$label' entries must be strings — skipped"
                return ParsedField(null, valid = false)
            }
            val token = parse(raw) ?: run {
                issues += "$where[$index]: unknown '$label' value '${raw.trim()}' — skipped"
                return ParsedField(null, valid = false)
            }
            if (token in out) {
                issues += "$where[$index]: duplicate '$label' value '${raw.trim()}' — skipped"
                return ParsedField(null, valid = false)
            }
            out += token
        }
        return ParsedField(out, valid = true)
    }

    /**
     * `size_estimate_mb` is accepted only when the catalog recorded a real
     * positive measurement; explicit null means "not measured" (never a guess).
     */
    private fun sizeEstimate(
        block: Map<*, *>,
        where: String,
        issues: MutableList<String>
    ): ParsedField<Double> {
        if (!block.containsKey(KEY_SIZE_ESTIMATE_MB) || block[KEY_SIZE_ESTIMATE_MB] == null) {
            return ParsedField(null, valid = true)
        }
        val value = (block[KEY_SIZE_ESTIMATE_MB] as? Number)?.toDouble()
        if (value == null || !value.isFinite() || value <= 0.0) {
            issues += "$where.$KEY_SIZE_ESTIMATE_MB: must be a positive finite number — skipped"
            return ParsedField(null, valid = false)
        }
        return ParsedField(value, valid = true)
    }

    private fun parsePrerequisites(
        value: Any?,
        where: String,
        issues: MutableList<String>
    ): ParsedField<List<String>> = stringList(
        value, where, KEY_PREREQUISITES, issues, MAX_PREREQUISITES, MAX_PREREQUISITE_CHARS
    )

    /**
     * `data_paths` names guest paths an app owns. Only absolute and `~/` paths
     * are accepted, the filesystem root and home root are refused (never an
     * app-owned path), and any `..` segment rejects the list so a future
     * cleanup UI cannot be tricked into walking outside the declared paths.
     */
    private fun parseDataPaths(
        value: Any?,
        where: String,
        issues: MutableList<String>
    ): ParsedField<List<String>> {
        val field = stringList(
            value, where, KEY_DATA_PATHS, issues, MAX_DATA_PATHS, MAX_DATA_PATH_CHARS
        )
        if (!field.valid) return field
        val invalid = field.value.orEmpty().firstOrNull { !isSafeDataPath(it) }
        if (invalid != null) {
            issues += "$where: '$KEY_DATA_PATHS' entry '$invalid' must be an absolute or " +
                "'~/' path without '..' — skipped"
            return ParsedField(null, valid = false)
        }
        return field
    }

    private fun isSafeDataPath(path: String): Boolean {
        val absolute = path.startsWith("/")
        val homeRelative = path.startsWith("~/")
        if (!absolute && !homeRelative) return false
        if (path == "/" || path == "~/") return false
        return path.split('/').none { it == ".." }
    }

    /**
     * `variants` maps a package-manager family to the commands it overrides.
     * A malformed/empty variant rejects the whole application: silently
     * dropping one manager's variant would fall back to another manager's
     * command, which is exactly the wrong-command bug this schema prevents.
     */
    private fun parseVariants(
        value: Any?,
        where: String,
        issues: MutableList<String>
    ): ParsedField<Map<String, QuickCommandVariant>> {
        if (value == null) return ParsedField(emptyMap(), valid = true)
        val block = value as? Map<*, *> ?: run {
            issues += "$where: must be a mapping of package manager → variant — skipped"
            return ParsedField(null, valid = false)
        }
        if (block.size > MAX_VARIANTS) {
            issues += "$where: exceeds $MAX_VARIANTS variants — skipped"
            return ParsedField(null, valid = false)
        }
        val out = linkedMapOf<String, QuickCommandVariant>()
        for ((rawKey, rawVariant) in block) {
            val manager = (rawKey as? String)?.trim()?.lowercase()
            if (manager == null || manager !in QuickCommandsCatalog.KNOWN_VARIANT_KEYS) {
                issues += "$where.$rawKey: unknown package manager (allowed: " +
                    QuickCommandsCatalog.KNOWN_VARIANT_KEYS.sorted().joinToString(", ") +
                    ") — skipped"
                return ParsedField(null, valid = false)
            }
            if (manager in out) {
                issues += "$where.$manager: duplicate variant — skipped"
                return ParsedField(null, valid = false)
            }
            val variantBlock = rawVariant as? Map<*, *> ?: run {
                issues += "$where.$manager: must be a mapping — skipped"
                return ParsedField(null, valid = false)
            }
            rejectUnknownKeys(
                variantBlock, "$where.$manager",
                KEY_VARIANT_INSTALL, KEY_VARIANT_REMOVE, KEY_VARIANT_UPDATE, KEY_VARIANT_LAUNCH
            )?.let {
                issues += "$where.$manager: $it — skipped"
                return ParsedField(null, valid = false)
            }
            val install = variantCommand(variantBlock, KEY_VARIANT_INSTALL, "$where.$manager", issues)
            if (!install.valid) return ParsedField(null, valid = false)
            val remove = variantCommand(variantBlock, KEY_VARIANT_REMOVE, "$where.$manager", issues)
            if (!remove.valid) return ParsedField(null, valid = false)
            val update = variantCommand(variantBlock, KEY_VARIANT_UPDATE, "$where.$manager", issues)
            if (!update.valid) return ParsedField(null, valid = false)
            val launch = variantCommand(variantBlock, KEY_VARIANT_LAUNCH, "$where.$manager", issues)
            if (!launch.valid) return ParsedField(null, valid = false)
            val variant = QuickCommandVariant(
                install = install.value,
                remove = remove.value,
                update = update.value,
                launch = launch.value
            )
            if (variant.isEmpty()) {
                issues += "$where.$manager: variant overrides nothing — skipped"
                return ParsedField(null, valid = false)
            }
            out[manager] = variant
        }
        if (out.isEmpty()) {
            issues += "$where: no usable variants — skipped"
            return ParsedField(null, valid = false)
        }
        return ParsedField(out, valid = true)
    }

    private fun variantCommand(
        block: Map<*, *>,
        key: String,
        where: String,
        issues: MutableList<String>
    ): ParsedField<String> {
        if (!block.containsKey(key) || block[key] == null) return ParsedField(null, valid = true)
        val command = commandText(block[key], where, issues, key = key)
            ?: return ParsedField(null, valid = false)
        return ParsedField(command, valid = true)
    }

    // ── scalar helpers ──────────────────────────────────────────────────

    /** A displayable single-line scalar, trimmed and length-capped; null when absent/empty. */
    private fun text(value: Any?, maxChars: Int): String? {
        val s = when (value) {
            null -> return null
            is String -> value
            is Long, is Int, is Double, is Float, is Boolean -> value.toString()
            else -> return null
        }
        val cleaned = s.map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .trim()
        if (cleaned.isEmpty()) return null
        return if (cleaned.length > maxChars) cleaned.take(maxChars).trimEnd() else cleaned
    }

    /**
     * The guest command: single-line (control characters refused — the exec
     * bridge and the card-consent rule both require it), non-blank,
     * length-capped. A malformed command value is recorded and the node is
     * skipped by the caller.
     */
    private fun commandText(
        value: Any?,
        where: String,
        issues: MutableList<String>,
        key: String = KEY_COMMAND
    ): String? {
        if (value == null) return null
        if (value !is String) {
            issues += "$where: '$key' must be a string — skipped"
            return null
        }
        if (value.any { it.isISOControl() }) {
            issues += "$where: '$key' contains control characters — skipped"
            return null
        }
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            issues += "$where: '$key' is blank — skipped"
            return null
        }
        if (trimmed.length > MAX_COMMAND_CHARS) {
            issues += "$where: '$key' exceeds $MAX_COMMAND_CHARS characters — skipped"
            return null
        }
        return trimmed
    }

    /** The one unknown-key check, shared by every mapping level. */
    private fun rejectUnknownKeys(block: Map<*, *>, where: String, vararg supported: String): String? {
        val allowed = supported.toSet()
        for (key in block.keys) {
            val k = key as? String ?: return "$where: non-string key"
            if (k !in allowed) return "unknown key '$k'"
        }
        return null
    }

    /** Deepest allowed nesting: category → group → application → action, with headroom. */
    private const val MAX_DEPTH = 5
}
