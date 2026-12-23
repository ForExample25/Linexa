package com.fem.linexa.ui.screens.workspace

import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.Color
import com.fem.linexa.R
import com.fem.linexa.domain.launcher.LauncherApp

/**
 * The application-brand icon layer of the Apps launcher.
 *
 * ## Why this exists (and why it is separate from `WorkspaceShortcuts.ICONS`)
 *
 * [WorkspaceShortcuts] resolves COMMAND/action icon keys: its fallback is the
 * terminal glyph, which is honest for a command card ("this runs in a
 * terminal"). An application tile is a different entity: it has a brand
 * identity that must not collapse to the terminal glyph just because the
 * catalog's `application` node declared no `icon:`.
 *
 * Resolution order — deliberately the same order documented by the launcher
 * redesign brief:
 *
 *  1. an explicit application-level icon key (`LauncherApp.iconKey`) that names
 *     a KNOWN application brand;
 *  2. a stable application id (`builtin:firefox-esr` → Firefox);
 *  3. the recognised brand vector for that identity;
 *  4. a category-specific fallback (Browsers → globe, Development → code…);
 *  5. [LauncherIconSpec] for the generic app symbol — never the terminal.
 *
 * The catalog is pure data (resource ids + colours), so resolution and the
 * "unknown app never falls back to Terminal" rule are JVM-testable.
 */
object LauncherIconCatalog {

    /** The final fallback brand key: a generic application symbol, not a terminal. */
    const val GENERIC_BRAND: String = "app"

    /**
     * Application-level icon keys (what an `application` node may declare in
     * `icon:`) mapped to a brand key. Only APPLICATION brand keys live here;
     * command keys such as `terminal`, `refresh` or `install` never resolve
     * through this table.
     */
    private val BY_ICON_KEY: Map<String, String> = mapOf(
        "firefox" to "firefox",
        "firefox-esr" to "firefox",
        "chromium" to "chromium",
        "chromium-browser" to "chromium",
        "code" to "vscode",
        "vscode" to "vscode",
        "visual-studio-code" to "vscode",
        "vlc" to "vlc",
        "libreoffice" to "libreoffice",
        "onlyoffice" to "onlyoffice",
        "gimp" to "gimp",
        "krita" to "krita",
        "thunderbird" to "thunderbird",
        "claude" to "claude",
        "claude-code" to "claude",
        "kdenlive" to "kdenlive",
        "octave" to "octave",
        "pycharm" to "pycharm",
        "python" to "python",
        "nodejs" to "node",
        "node" to "node",
        "java" to "java",
        "openjdk" to "java",
        "golang" to "go",
        "go" to "go",
        "rust" to "rust",
        "git" to "git",
        "wine" to "wine",
        "vim" to "vim",
        "gcc" to "gcc",
        "cmake" to "cmake",
        "htop" to "htop",
        "btop" to "btop",
        "ssh" to "ssh",
        "curl" to "curl",
        "network" to "network",
        "tools" to "tools"
    )

    /**
     * Stable application ids → brand keys. This is the catalog-independent
     * identity layer: a distribution branch may rename a display string, but
     * the id stays `builtin:firefox-esr`, so the icon cannot drift with
     * translation or catalog prose.
     */
    private val BY_APP_ID: Map<String, String> = mapOf(
        "onlyoffice" to "onlyoffice",
        "libreoffice" to "libreoffice",
        "gimp" to "gimp",
        "krita" to "krita",
        "octave" to "octave",
        "kdenlive" to "kdenlive",
        "visual-studio-code" to "vscode",
        "vlc" to "vlc",
        "thunderbird" to "thunderbird",
        "chromium-browser" to "chromium",
        "chromium" to "chromium",
        "firefox-esr" to "firefox",
        "firefox" to "firefox",
        "pycharm" to "pycharm",
        "build-essential" to "gcc",
        "build-tools" to "gcc",
        "base-devel" to "gcc",
        "build-base" to "gcc",
        "cmake" to "cmake",
        "python3" to "python",
        "python" to "python",
        "nodejs" to "node",
        "node" to "node",
        "openjdk" to "java",
        "java" to "java",
        "golang" to "go",
        "go" to "go",
        "rust" to "rust",
        "git" to "git",
        "claude-code" to "claude",
        "claude" to "claude",
        "wine" to "wine",
        "net-tools" to "network",
        "curl-wget" to "curl",
        "openssh-client" to "ssh",
        "core-tools" to "tools",
        "htop" to "htop",
        "vim" to "vim",
        "btop" to "btop"
    )

    /**
     * Brand keys → their bundled line vector.
     *
     * Every mark is monochrome line art drawn in a 48-unit space (one 3.0
     * stroke weight, round caps/joins, art inside a 7..41 safe box): the
     * tonal plate supplies the colour, one on-container glyph supplies the
     * drawing. No bitmap, no photographic fill — the whole grid speaks one
     * visual language, and a brand may not silently borrow the terminal
     * glyph. `scripts/launcher-icons/gen_app_icons.py` generates the files.
     */
    private val BRANDS: Map<String, LauncherIconSpec> = mapOf(
        // Application brands.
        "firefox" to LauncherIconSpec(R.drawable.ic_app_firefox, "firefox", glyphFraction = 0.50f),
        "chromium" to LauncherIconSpec(R.drawable.ic_app_chromium, "chromium", glyphFraction = 0.50f),
        "vscode" to LauncherIconSpec(R.drawable.ic_app_vscode, "vscode", glyphFraction = 0.50f),
        "vlc" to LauncherIconSpec(R.drawable.ic_app_vlc, "vlc", glyphFraction = 0.50f),
        "libreoffice" to LauncherIconSpec(R.drawable.ic_app_libreoffice, "libreoffice", glyphFraction = 0.50f),
        "gimp" to LauncherIconSpec(R.drawable.ic_app_gimp, "gimp", glyphFraction = 0.50f),
        "krita" to LauncherIconSpec(R.drawable.ic_app_krita, "krita", glyphFraction = 0.50f),
        "thunderbird" to LauncherIconSpec(R.drawable.ic_app_thunderbird, "thunderbird", glyphFraction = 0.50f),
        "claude" to LauncherIconSpec(R.drawable.ic_app_claude, "claude", glyphFraction = 0.50f),
        "onlyoffice" to LauncherIconSpec(R.drawable.ic_app_onlyoffice, "onlyoffice", glyphFraction = 0.50f),
        "kdenlive" to LauncherIconSpec(R.drawable.ic_app_kdenlive, "kdenlive", glyphFraction = 0.50f),
        "octave" to LauncherIconSpec(R.drawable.ic_app_octave, "octave", glyphFraction = 0.50f),
        "pycharm" to LauncherIconSpec(R.drawable.ic_app_pycharm, "pycharm", glyphFraction = 0.50f),
        "python" to LauncherIconSpec(R.drawable.ic_app_python, "python", glyphFraction = 0.50f),
        "node" to LauncherIconSpec(R.drawable.ic_app_node, "node", glyphFraction = 0.50f),
        "java" to LauncherIconSpec(R.drawable.ic_app_java, "java", glyphFraction = 0.50f),
        "go" to LauncherIconSpec(R.drawable.ic_app_go, "go", glyphFraction = 0.50f),
        "rust" to LauncherIconSpec(R.drawable.ic_app_rust, "rust", glyphFraction = 0.50f),
        "git" to LauncherIconSpec(R.drawable.ic_app_git, "git", glyphFraction = 0.50f),
        "wine" to LauncherIconSpec(R.drawable.ic_app_wine, "wine", glyphFraction = 0.50f),
        "vim" to LauncherIconSpec(R.drawable.ic_app_vim, "vim", glyphFraction = 0.50f),
        "gcc" to LauncherIconSpec(R.drawable.ic_app_gcc, "gcc", glyphFraction = 0.50f),
        "cmake" to LauncherIconSpec(R.drawable.ic_app_cmake, "cmake", glyphFraction = 0.50f),
        "htop" to LauncherIconSpec(R.drawable.ic_app_htop, "htop", glyphFraction = 0.50f),
        "btop" to LauncherIconSpec(R.drawable.ic_app_btop, "btop", glyphFraction = 0.50f),
        "ssh" to LauncherIconSpec(R.drawable.ic_app_ssh, "ssh", glyphFraction = 0.50f),
        "curl" to LauncherIconSpec(R.drawable.ic_app_curl, "curl", glyphFraction = 0.50f),
        "tools" to LauncherIconSpec(R.drawable.ic_app_tools, "tools", glyphFraction = 0.50f),
        "network" to LauncherIconSpec(R.drawable.ic_app_network, "network", glyphFraction = 0.50f),
        "app" to LauncherIconSpec(R.drawable.ic_app_generic, "app", glyphFraction = 0.50f),
        // Category fallbacks (step 4 of the resolution order).
        "cat_browser" to LauncherIconSpec(R.drawable.ic_app_cat_browser, "cat_browser", glyphFraction = 0.50f),
        "cat_dev" to LauncherIconSpec(R.drawable.ic_app_cat_dev, "cat_dev", glyphFraction = 0.50f),
        "cat_software" to LauncherIconSpec(R.drawable.ic_app_cat_software, "cat_software", glyphFraction = 0.50f),
        "cat_media" to LauncherIconSpec(R.drawable.ic_app_cat_media, "cat_media", glyphFraction = 0.50f),
        "cat_graphics" to LauncherIconSpec(R.drawable.ic_app_cat_graphics, "cat_graphics", glyphFraction = 0.50f),
        "cat_science" to LauncherIconSpec(R.drawable.ic_app_cat_science, "cat_science", glyphFraction = 0.50f),
        "cat_network" to LauncherIconSpec(R.drawable.ic_app_cat_network, "cat_network", glyphFraction = 0.50f),
        "cat_system" to LauncherIconSpec(R.drawable.ic_app_cat_system, "cat_system", glyphFraction = 0.50f),
        "cat_windows" to LauncherIconSpec(R.drawable.ic_app_cat_windows, "cat_windows", glyphFraction = 0.50f),
        "cat_tools" to LauncherIconSpec(R.drawable.ic_app_cat_tools, "cat_tools", glyphFraction = 0.50f),
    )

    /** Resolves the icon for one launcher row. */
    fun resolve(app: LauncherApp): LauncherIconSpec =
        resolve(app.id, app.iconKey, app.category)

    /**
     * Resolution for one application, in the documented order. [iconKey] is
     * only honoured when it names an APPLICATION brand; a command key such as
     * `terminal` falls through to the stable-id/category path instead of
     * branding an app with an action glyph.
     */
    fun resolve(appId: String, iconKey: String?, category: String?): LauncherIconSpec {
        val brandFromKey = iconKey?.trim()?.lowercase()?.let(BY_ICON_KEY::get)
        if (brandFromKey != null) return specOf(brandFromKey)

        val stableId = appId.substringAfter(':').trim().lowercase()
        val brandFromId = BY_APP_ID[stableId]
        if (brandFromId != null) return specOf(brandFromId)

        val categoryBrand = categoryBrandOf(category)
        return specOf(categoryBrand ?: GENERIC_BRAND)
    }

    /** The spec for [brandKey], falling back to the generic application mark. */
    fun specOf(brandKey: String): LauncherIconSpec =
        BRANDS[brandKey] ?: BRANDS.getValue(GENERIC_BRAND)

    /** Every brand key the catalog knows — for documentation/tests. */
    fun brandKeys(): List<String> = BRANDS.keys.sorted()

    /** The stable application id without the `builtin:` namespace. */
    fun stableAppId(appId: String): String = appId.substringAfter(':').trim().lowercase()

    /** Category-specific fallback brand, or null when no category is recognised. */
    fun categoryBrandOf(category: String?): String? {
        val value = category?.trim()?.lowercase() ?: return null
        return when {
            value.contains("browser") -> "cat_browser"
            // Windows first: "Windows Software" is a Windows category, not a
            // generic software one.
            value.contains("windows") -> "cat_windows"
            value.contains("dev") -> "cat_dev"
            value.contains("software") -> "cat_software"
            value.contains("network") -> "cat_network"
            value.contains("shell") || value.contains("utilit") -> "cat_tools"
            value.contains("system") -> "cat_system"
            value.contains("media") || value.contains("video") || value.contains("audio") -> "cat_media"
            value.contains("graphic") || value.contains("image") || value.contains("paint") -> "cat_graphics"
            value.contains("science") || value.contains("math") -> "cat_science"
            else -> null
        }
    }
}

/**
 * One application icon's presentation.
 *
 * Every mark is LINE ART: a single-colour vector drawn in a 48-unit space and
 * tinted at draw time. The badge's plate carries the identity colour; the
 * glyph is one same-hue line drawing, so a grid of very different brands
 * still reads as one system rather than a wall of mismatched photographs.
 *
 * @param drawableRes the bundled line vector (no network, no runtime lookup).
 * @param brandKey the stable brand identity this spec belongs to.
 * @param glyphFraction the drawable's share of the badge's side. The art spans
 *   ~75% of its 48-unit viewport, so 0.50 puts the visible glyph at ~37% of
 *   the plate — the proportion of the approved reference.
 * @param opticalOffsetY a fraction of the badge side; positive moves the glyph
 *   down. Used to optically centre marks whose visual mass sits high.
 */
data class LauncherIconSpec(
    @DrawableRes val drawableRes: Int,
    val brandKey: String,
    val glyphFraction: Float = 0.50f,
    val opticalOffsetY: Float = 0f
)

/**
 * The curated badge palette — twelve TONAL identities.
 *
 * Each identity is a (container, on-container) pair in the Material tonal
 * style: a soft pastel plate with a dark, same-hue glyph in light themes, and
 * a deep muted plate with a pale same-hue glyph in dark themes. The first
 * three pairs are sampled from the approved reference (cyan, mint, sage); the
 * rest extend the same lightness/chroma band so the grid never shouts.
 *
 * Plates are always FLAT: no gradient, sheen or outline. Identity is colour
 * plus silhouette; depth comes from the press feedback, not from decoration.
 * These stay outside the theme's semantic accents on purpose — an app icon is
 * an identity, not a status colour, so it must never read as "error".
 */
object LauncherBadgePalette {

    /** One plate colour and the glyph colour drawn on it. */
    data class Tone(val container: Color, val onContainer: Color)

    private val LIGHT: List<Tone> = listOf(
        Tone(Color(0xFFC4F1F7), Color(0xFF335C62)), // cyan
        Tone(Color(0xFFBDEED1), Color(0xFF315B45)), // mint
        Tone(Color(0xFFD3E8D9), Color(0xFF3C5B4A)), // sage
        Tone(Color(0xFFCFE3F8), Color(0xFF2F4D6E)), // sky
        Tone(Color(0xFFDDD7F7), Color(0xFF4A3F75)), // lavender
        Tone(Color(0xFFFADBCB), Color(0xFF6B3D28)), // peach
        Tone(Color(0xFFF6EBB5), Color(0xFF5C4B12)), // butter
        Tone(Color(0xFFF8D6E0), Color(0xFF6E3347)), // rose
        Tone(Color(0xFFDDEFB8), Color(0xFF455A1A)), // lime
        Tone(Color(0xFFECD6F0), Color(0xFF62386B)), // orchid
        Tone(Color(0xFFBDEBE4), Color(0xFF1F5C55)), // aqua
        Tone(Color(0xFFE9E0D2), Color(0xFF5C5040))  // sand
    )

    private val DARK: List<Tone> = listOf(
        Tone(Color(0xFF345256), Color(0xFFD4E5E8)), // cyan
        Tone(Color(0xFF345644), Color(0xFFD4E7DD)), // mint
        Tone(Color(0xFF345643), Color(0xFFD7E4DD)), // sage
        Tone(Color(0xFF344456), Color(0xFFD1DDEA)), // sky
        Tone(Color(0xFF3B3456), Color(0xFFD8D4E7)), // lavender
        Tone(Color(0xFF583E31), Color(0xFFECD8CF)), // peach
        Tone(Color(0xFF625428), Color(0xFFF3E9C9)), // butter
        Tone(Color(0xFF56343F), Color(0xFFE9D2DA)), // rose
        Tone(Color(0xFF4D5C2D), Color(0xFFE4EFCC)), // lime
        Tone(Color(0xFF503456), Color(0xFFE4D4E8)), // orchid
        Tone(Color(0xFF305A55), Color(0xFFCEEDEA)), // aqua
        Tone(Color(0xFF564734), Color(0xFFE4DFD8))  // sand
    )

    /** How many identities exist (light and dark tables are index-aligned). */
    val size: Int get() = LIGHT.size

    /** The tone at [index] for the given theme brightness. */
    fun toneAt(index: Int, dark: Boolean): Tone =
        (if (dark) DARK else LIGHT)[index.mod(LIGHT.size)]
}

/**
 * The twenty badge silhouettes, hand-picked from the shape catalogue
 * (`linexa-shape-picker.html`; the number is the picker's number).
 *
 * Sixteen are free-form silhouettes, four are corner styles (leaf, bubble,
 * teardrop, mixed). Which app gets which one is NOT random: see
 * [LauncherBadgeFamily] — an application's silhouette and colour come from its
 * TYPE, so a browser, an IDE and a media player each read as a recognisable
 * group at a glance.
 */
enum class LauncherShapeKind {
    PILL_RISING,    // 1
    COOKIE7,        // 4
    COOKIE12,       // 5
    COOKIE6,        // 6
    COOKIE4,        // 7
    GEM,            // 8
    HEXAGON_FLAT,   // 9
    PENTAGON,       // 10
    GHOST,          // 13
    CLOVER4,        // 14
    CLOVER8,        // 15
    FLOWER8,        // 17
    SOFT_BURST12,   // 18
    SUNNY8,         // 19
    SOFT_DIAMOND,   // 21
    PEBBLE,         // 22
    LEAF,           // 38
    BUBBLE,         // 40
    TEARDROP,       // 42
    MIXED           // 43
}

/**
 * The TYPE of an application, as far as its badge is concerned.
 *
 * Each family owns a small pool of silhouettes and a tonal identity (a primary
 * tone used two times out of three, plus one secondary sibling). Inside a family
 * the stable app id picks from the pool, so the three IDEs are visibly "the same
 * kind of thing" while still being told apart by logo and by the pool's variety.
 *
 * Tone numbers index [LauncherBadgePalette] (0 cyan, 1 mint, 2 sage, 3 sky,
 * 4 lavender, 5 peach, 6 butter, 7 rose, 8 lime, 9 orchid, 10 aqua, 11 sand).
 *
 * Every shape appears in at least one pool, and the primary tones of the nine
 * real families are all different, so two families never share their main colour.
 */
enum class LauncherBadgeFamily(
    val shapes: List<LauncherShapeKind>,
    val tones: List<Int>
) {
    BROWSER(
        listOf(LauncherShapeKind.PILL_RISING, LauncherShapeKind.SOFT_DIAMOND, LauncherShapeKind.PEBBLE),
        listOf(0, 0, 3)
    ),
    NETWORK(
        listOf(LauncherShapeKind.CLOVER4, LauncherShapeKind.CLOVER8, LauncherShapeKind.FLOWER8),
        listOf(10, 10, 0)
    ),
    DEVELOPMENT(
        listOf(LauncherShapeKind.GEM, LauncherShapeKind.HEXAGON_FLAT, LauncherShapeKind.PENTAGON),
        listOf(4, 4, 9)
    ),
    OFFICE(
        listOf(LauncherShapeKind.COOKIE7, LauncherShapeKind.COOKIE12, LauncherShapeKind.COOKIE6),
        listOf(1, 1, 2)
    ),
    MEDIA(
        listOf(LauncherShapeKind.SUNNY8, LauncherShapeKind.SOFT_BURST12, LauncherShapeKind.COOKIE4),
        listOf(6, 6, 5)
    ),
    GRAPHICS(
        listOf(LauncherShapeKind.TEARDROP, LauncherShapeKind.LEAF, LauncherShapeKind.GHOST),
        listOf(7, 7, 5)
    ),
    SCIENCE(
        listOf(LauncherShapeKind.BUBBLE, LauncherShapeKind.MIXED, LauncherShapeKind.PEBBLE),
        listOf(8, 8, 1)
    ),
    SYSTEM(
        listOf(LauncherShapeKind.MIXED, LauncherShapeKind.BUBBLE, LauncherShapeKind.PENTAGON),
        listOf(11, 11, 2)
    ),
    WINDOWS(
        listOf(LauncherShapeKind.SOFT_DIAMOND, LauncherShapeKind.BUBBLE, LauncherShapeKind.GHOST),
        listOf(3, 3, 4)
    ),
    GENERIC(
        listOf(LauncherShapeKind.COOKIE7, LauncherShapeKind.PEBBLE, LauncherShapeKind.GEM),
        listOf(2, 2, 11)
    );

    companion object {
        /**
         * The family of a brand key (`LauncherIconSpec.brandKey`). Category
         * fallbacks (`cat_*`) map to the same family as the brands of that
         * category, so an unrecognised "Browsers" app still looks like a browser.
         */
        fun ofBrand(brandKey: String): LauncherBadgeFamily = when (brandKey) {
            "firefox", "chromium", "cat_browser" -> BROWSER
            "network", "ssh", "curl", "cat_network" -> NETWORK
            "vscode", "pycharm", "vim", "python", "node", "java", "go", "rust", "git",
            "gcc", "cmake", "claude", "cat_dev" -> DEVELOPMENT
            "libreoffice", "onlyoffice", "thunderbird", "cat_software" -> OFFICE
            "vlc", "kdenlive", "cat_media" -> MEDIA
            "gimp", "krita", "cat_graphics" -> GRAPHICS
            "octave", "cat_science" -> SCIENCE
            "htop", "btop", "tools", "cat_system", "cat_tools" -> SYSTEM
            "wine", "cat_windows" -> WINDOWS
            else -> GENERIC
        }
    }
}

/**
 * Stable visual identity of one application badge.
 *
 * The TYPE (family) fixes the pool of silhouettes and the tonal identity; a
 * hash of the stable app id then picks inside that pool, so a tile keeps its
 * look across recomposition, scrolling, filtering and process restarts.
 * FNV-1a plus an avalanche finaliser is used instead of `String.hashCode()`
 * because catalog ids share a long `builtin:` prefix.
 */
object LauncherBadgeIdentity {

    /** The family an application belongs to, from its resolved brand key. */
    fun familyOf(brandKey: String): LauncherBadgeFamily = LauncherBadgeFamily.ofBrand(brandKey)

    /** The silhouette of [appId]: a member of its family's pool. */
    fun shapeFor(appId: String, brandKey: String): LauncherShapeKind {
        val pool = familyOf(brandKey).shapes
        return pool[(hash("org:$appId", SHAPE_SEED) % pool.size.toLong()).toInt()]
    }

    /** The [LauncherBadgePalette] index of [appId]: a member of its family's tones. */
    fun toneIndexFor(appId: String, brandKey: String): Int {
        val pool = familyOf(brandKey).tones
        return pool[(hash("tone:$appId", TONE_SEED) % pool.size.toLong()).toInt()]
    }

    /**
     * Kept for API stability and always 0: the approved reference carries its
     * individuality in colour and silhouette, and tilting a plate on top of an
     * already-tilted pill read as a mistake. The brand mark never rotates.
     */
    @Suppress("UNUSED_PARAMETER")
    fun rotationDegrees(appId: String): Float = 0f

    /**
     * The identity hash: FNV-1a plus a 32-bit avalanche finaliser.
     *
     * FNV-1a alone is a poor *index* hash for a catalog whose ids all share a
     * `builtin:` prefix — the low bits correlate with the suffix — and it
     * produced three adjacent shape collisions in the shipped catalog order.
     * The murmur3 `fmix32` finaliser costs four instructions and decorrelates
     * the bits, so neighbouring applications stop landing on the same
     * silhouette/colour. The seeds below are fixed and were checked against
     * the shipped catalog order (see `LauncherIconCatalogTest`).
     */
    fun hash(value: String, seed: Int): Long = fmix32(fnv1a(value, seed))

    /** 32-bit murmur3 finaliser. */
    fun fmix32(value: Long): Long {
        var h = value and 0xFFFFFFFFL
        h = h xor (h ushr 16)
        h = (h * 0x85EBCA6BL) and 0xFFFFFFFFL
        h = h xor (h ushr 13)
        h = (h * 0xC2B2AE35L) and 0xFFFFFFFFL
        h = h xor (h ushr 16)
        return h and 0xFFFFFFFFL
    }

    /**
     * 32-bit FNV-1a. Kept public for the determinism tests; not a security
     * primitive.
     */
    fun fnv1a(value: String, seed: Int = 0x811C9DC5.toInt()): Long {
        var hash = seed.toLong() and 0xFFFFFFFFL
        for (byte in value.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xFFL)
            hash = (hash * 0x01000193L) and 0xFFFFFFFFL
        }
        return hash
    }

    /** Golden-ratio 32-bit constant: a decorrelated shape seed. */
    private const val SHAPE_SEED: Int = 0x9E3779B9.toInt()

    /** A second, independent seed so the tone choice never mirrors the shape choice. */
    private const val TONE_SEED: Int = 0x85EBCA6B.toInt()
}

/**
 * Installation-state → visual transformation. Pure, so the "installed is
 * full colour, not-installed keeps its colour but carries a download cue,
 * unknown is neutral" contract is asserted without a screenshot.
 *
 * The measured state itself still comes exclusively from [AppInstallTracker];
 * this object only decides how that state is painted.
 *
 * Design note: an app that is not installed yet is the NORMAL first-run state
 * of every fresh workspace, so it must still look good. The old rule faded the
 * whole badge to 45% which, on a dark surface, turned every plate muddy. The
 * plate now stays colourful (only softened) and the "not here yet" fact is
 * carried by a small download chip instead of by lost contrast.
 */
object LauncherInstallVisual {

    /**
     * @param badgeAlpha opacity of the complete badge (plate + logo).
     * @param neutralPlate true for an unmeasured state: a neutral plate that is
     *   visually distinct from both installed and not-installed.
     * @param showProgress true while a package operation is genuinely running.
     * @param showInstallCue true when a small "download" chip marks an app
     *   that is measured absent.
     */
    data class Visual(
        val badgeAlpha: Float,
        val neutralPlate: Boolean,
        val showProgress: Boolean,
        val showInstallCue: Boolean = false
    )

    fun of(status: AppStatePolicy.TileStatus): Visual = when (status) {
        AppStatePolicy.TileStatus.INSTALLED,
        AppStatePolicy.TileStatus.RUNNING ->
            Visual(badgeAlpha = 1f, neutralPlate = false, showProgress = false)

        // Measured absent: softened, still colourful, with the download chip.
        AppStatePolicy.TileStatus.NOT_INSTALLED,
        AppStatePolicy.TileStatus.FAILED,
        AppStatePolicy.TileStatus.CANCELLED ->
            Visual(
                badgeAlpha = 0.78f,
                neutralPlate = false,
                showProgress = false,
                showInstallCue = true
            )

        // Never classify an unmeasured app as not-installed. Neutral plate,
        // near-full opacity, and no fabricated progress.
        AppStatePolicy.TileStatus.UNKNOWN ->
            Visual(badgeAlpha = 0.92f, neutralPlate = true, showProgress = false)

        // Work in flight: visibly not-yet-installed until verification lands.
        AppStatePolicy.TileStatus.INSTALLING,
        AppStatePolicy.TileStatus.VERIFYING,
        AppStatePolicy.TileStatus.UPDATING ->
            Visual(badgeAlpha = 0.72f, neutralPlate = false, showProgress = true)

        // Removal happens on an installed app; keep it bright until the
        // coordinator reports the verified removal.
        AppStatePolicy.TileStatus.REMOVING ->
            Visual(badgeAlpha = 1f, neutralPlate = false, showProgress = true)

        // A durable marker means "interrupted, waiting for reconciliation".
        AppStatePolicy.TileStatus.INTERRUPTED ->
            Visual(badgeAlpha = 0.85f, neutralPlate = true, showProgress = false)
    }
}

/**
 * Responsive grid policy for the Apps launcher.
 *
 * Column count comes from the ACTUAL available width (the grid is already
 * inside the workspace gutter), not from a device bucket. The badge is then
 * derived from the resulting cell width, so icon size, logo scale, spacing and
 * touch target stay in proportion on every screen.
 *
 * The user-facing target after the 2026-12 review:
 *  - narrow phone (2 columns): ~76–96dp badge;
 *  - typical phone (3 columns): ~80–96dp;
 *  - tablet / wide (up to 6 columns): up to ~104dp.
 */
object LauncherGridSizing {

    const val MIN_COLUMNS = 2
    const val MAX_COLUMNS = 6

    /** Gap between cells; also used by the grid's arrangements. */
    const val HORIZONTAL_GAP_DP = 10

    /** The narrowest cell that still holds a comfortable badge + name. */
    const val MIN_CELL_DP = 92

    const val MIN_BADGE_DP = 76
    const val MAX_PHONE_BADGE_DP = 96
    const val MAX_TABLET_BADGE_DP = 104

    /** Below this width the layout is a phone; above it, a tablet/wide window. */
    const val TABLET_WIDTH_DP = 600

    /** Column count for [availableWidthDp]. */
    fun columnsFor(availableWidthDp: Float): Int {
        val width = availableWidthDp.coerceAtLeast(0f)
        if (width <= 0f) return MIN_COLUMNS
        val fit = ((width + HORIZONTAL_GAP_DP) / (MIN_CELL_DP + HORIZONTAL_GAP_DP)).toInt()
        return fit.coerceIn(MIN_COLUMNS, MAX_COLUMNS)
    }

    /** Width of one cell after [columnsFor] columns and the horizontal gaps. */
    fun cellWidthDp(availableWidthDp: Float, columns: Int = columnsFor(availableWidthDp)): Float {
        val safeColumns = columns.coerceIn(MIN_COLUMNS, MAX_COLUMNS)
        val usable = (availableWidthDp - HORIZONTAL_GAP_DP * (safeColumns - 1)).coerceAtLeast(0f)
        return usable / safeColumns
    }

    /** The badge side for a cell: 88% of the cell, clamped to the device band. */
    fun badgeSizeDp(availableWidthDp: Float, columns: Int = columnsFor(availableWidthDp)): Float {
        val cell = cellWidthDp(availableWidthDp, columns)
        val tablet = availableWidthDp >= TABLET_WIDTH_DP
        val max = if (tablet) MAX_TABLET_BADGE_DP else MAX_PHONE_BADGE_DP
        val min = if (tablet) 84 else MIN_BADGE_DP
        // 0.88 keeps the badge dominant without letting the name line become
        // a caption under a wall of colour.
        return (cell * 0.88f).coerceIn(min.toFloat(), max.toFloat())
    }

    /** The complete sizing decision for one grid width. */
    data class Metrics(
        val columns: Int,
        val cellWidthDp: Float,
        val badgeSizeDp: Float
    )

    fun metricsFor(availableWidthDp: Float): Metrics {
        val columns = columnsFor(availableWidthDp)
        return Metrics(
            columns = columns,
            cellWidthDp = cellWidthDp(availableWidthDp, columns),
            badgeSizeDp = badgeSizeDp(availableWidthDp, columns)
        )
    }
}
