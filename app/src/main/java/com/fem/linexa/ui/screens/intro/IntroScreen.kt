package com.fem.linexa.ui.screens.intro

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fem.linexa.R
import com.fem.linexa.domain.distro.DistroCatalog
import com.fem.linexa.domain.distro.DistroManifest
import com.fem.linexa.domain.settings.AppLanguage
import com.fem.linexa.ui.components.DistroIdentity
import com.fem.linexa.ui.components.DistroLogo
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HIconGhost
import com.fem.linexa.ui.components.haven.HRow
import com.fem.linexa.ui.components.haven.HSheet
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HDot
import com.fem.linexa.ui.components.haven.HStorageBar
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenScript
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.ShapeRole
import com.fem.linexa.ui.i18n.mirrorInRtl
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Which "Add a workspace" destination the finished Intro opens. */
enum class IntroPath {
    /** Guided path: open the distro catalog picker. */
    GUIDED,

    /** Advanced path: open the RootFS import pane. */
    MANUAL
}

private data class IntroPage(
    @StringRes val eyebrow: Int,
    @StringRes val title: Int,
    @StringRes val body: Int
)

private val IntroPages = listOf(
    IntroPage(R.string.intro_eyebrow_welcome, R.string.intro_title_welcome, R.string.intro_body_welcome),
    IntroPage(R.string.intro_eyebrow_workspaces, R.string.intro_title_workspaces, R.string.intro_body_workspaces),
    IntroPage(R.string.intro_eyebrow_tools, R.string.intro_title_tools, R.string.intro_body_tools),
    IntroPage(R.string.intro_eyebrow_your_way, R.string.intro_title_your_way, R.string.intro_body_your_way)
)

/**
 * The first-run Intro: a short brand splash followed by four story pages
 * (welcome → distro orbit → workspace stack → terminal/tiles → two paths).
 *
 * The screen owns presentation only. [IntroViewModel] decides that it should be
 * shown and records completion; this composable reports how the user chose to
 * continue via [onComplete].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun IntroScreen(
    appLanguage: AppLanguage,
    onLanguageChange: (AppLanguage) -> Unit,
    onComplete: (IntroPath) -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    var splashFinished by rememberSaveable { mutableStateOf(false) }
    var languageOpen by rememberSaveable { mutableStateOf(false) }
    val pagerState = rememberPagerState(pageCount = { IntroPages.size })
    val scope = rememberCoroutineScope()
    val lastPage = IntroPages.lastIndex
    val current = pagerState.currentPage

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(h.bg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            IntroTopBar(
                pageCount = IntroPages.size,
                currentPage = current,
                showSkip = current < lastPage,
                onLanguage = { languageOpen = true },
                onSkip = {
                    scope.launch {
                        pagerState.animateScrollToPage(lastPage)
                    }
                }
            )

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                key = { it }
            ) { page ->
                IntroPageContent(
                    page = page,
                    active = current == page,
                    isLast = page == lastPage,
                    onNext = {
                        scope.launch {
                            pagerState.animateScrollToPage((page + 1).coerceAtMost(lastPage))
                        }
                    },
                    onComplete = onComplete
                )
            }
        }

        if (languageOpen) {
            IntroLanguageSheet(
                appLanguage = appLanguage,
                onSelect = {
                    onLanguageChange(it)
                    languageOpen = false
                },
                onDismiss = { languageOpen = false }
            )
        }

        if (!splashFinished) {
            SplashOverlay(onFinished = { splashFinished = true })
        }
    }
}

// ─────────────────────────── Language picker ───────────────────────────────

/**
 * The Intro's own language switch. Before this, the first-run story could only
 * be read in whatever language the device or a previous install had chosen,
 * which made the Intro unusable for someone who could not read it. The picker
 * is the same set as Settings; choosing a language re-composes the overlay in
 * place, so the story stays on the same page.
 */
@Composable
private fun IntroLanguageSheet(
    appLanguage: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
    onDismiss: () -> Unit
) {
    HSheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.global_settings_language_group)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            HCard(tight = true) {
                IntroLanguages.forEachIndexed { index, (language, labelRes) ->
                    HRow(
                        title = stringResource(labelRes),
                        description = if (language == AppLanguage.SYSTEM) {
                            stringResource(R.string.global_settings_language_system_desc)
                        } else {
                            null
                        },
                        onClick = { onSelect(language) },
                        trailing = if (appLanguage == language) {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_haven_check),
                                    contentDescription = stringResource(
                                        R.string.global_settings_language_selected
                                    ),
                                    tint = HavenTheme.colors.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else {
                            null
                        }
                    )
                    if (index < IntroLanguages.lastIndex) HHairline()
                }
            }
        }
    }
}

/** Settings' language set, in the same order. */
private val IntroLanguages = listOf(
    AppLanguage.SYSTEM to R.string.global_settings_language_system,
    AppLanguage.ENGLISH to R.string.global_settings_language_english,
    AppLanguage.PERSIAN to R.string.global_settings_language_persian,
    AppLanguage.CHINESE to R.string.global_settings_language_chinese,
    AppLanguage.HINDI to R.string.global_settings_language_hindi,
    AppLanguage.RUSSIAN to R.string.global_settings_language_russian,
    AppLanguage.ARABIC to R.string.global_settings_language_arabic,
    AppLanguage.GERMAN to R.string.global_settings_language_german,
    AppLanguage.FRENCH to R.string.global_settings_language_french,
    AppLanguage.SPANISH to R.string.global_settings_language_spanish,
    AppLanguage.PORTUGUESE to R.string.global_settings_language_portuguese,
    AppLanguage.JAPANESE to R.string.global_settings_language_japanese
)

// ─────────────────────────────── Splash ────────────────────────────────────

@Composable
private fun SplashOverlay(onFinished: () -> Unit) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val reduce = !motions.animationsEnabled
    var leaving by remember { mutableStateOf(false) }

    val markScale = remember { Animatable(if (reduce) 1f else 0.55f) }
    val markAlpha = remember { Animatable(if (reduce) 1f else 0f) }
    val glow = remember { Animatable(if (reduce) 1f else 0f) }
    val wordAlpha = remember { Animatable(if (reduce) 1f else 0f) }
    val wordRise = remember { Animatable(if (reduce) 0f else 12f) }
    val tagAlpha = remember { Animatable(if (reduce) 1f else 0f) }
    val tagRise = remember { Animatable(if (reduce) 0f else 8f) }

    LaunchedEffect(Unit) {
        if (!reduce) {
            launch {
                delay(80)
                glow.animateTo(0.55f, tween(1400, easing = FastOutSlowInEasing))
            }
            launch {
                markAlpha.animateTo(1f, tween(260, easing = FastOutSlowInEasing))
                markScale.animateTo(
                    targetValue = 1f,
                    animationSpec = spring(dampingRatio = 0.62f, stiffness = 420f)
                )
            }
            launch {
                delay(780)
                wordAlpha.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
                wordRise.animateTo(0f, tween(420, easing = FastOutSlowInEasing))
            }
            launch {
                delay(950)
                tagAlpha.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
                tagRise.animateTo(0f, tween(420, easing = FastOutSlowInEasing))
            }
        }
        delay(if (reduce) 900 else 2700)
        leaving = true
    }

    val leaveAlpha by animateFloatAsState(
        targetValue = if (leaving) 0f else 1f,
        animationSpec = tween(if (reduce) 0 else 300),
        label = "splash-alpha"
    )
    val leaveScale by animateFloatAsState(
        targetValue = if (leaving) 1.04f else 1f,
        animationSpec = tween(if (reduce) 0 else 420),
        label = "splash-scale"
    )

    LaunchedEffect(leaving) {
        if (leaving) {
            delay(if (reduce) 0 else 320)
            onFinished()
        }
    }

    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = leaveAlpha
                scaleX = leaveScale
                scaleY = leaveScale
            }
            .background(h.bg)
            .clickable(
                interactionSource = interaction,
                indication = null
            ) { leaving = true }
            .semantics { contentDescription = "Linexa" },
        contentAlignment = Alignment.Center
    ) {
        // Soft brand glow behind the mark.
        Box(
            modifier = Modifier
                .size(340.dp)
                .graphicsLayer {
                    alpha = glow.value
                    scaleX = 0.5f + 0.5f * glow.value
                    scaleY = 0.5f + 0.5f * glow.value
                }
                .background(
                    Brush.radialGradient(
                        colors = listOf(h.primary.copy(alpha = 0.22f), Color.Transparent)
                    ),
                    CircleShape
                )
        )

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            LinexaMarkTile(
                size = 132.dp,
                modifier = Modifier
                    .graphicsLayer {
                        alpha = markAlpha.value
                        scaleX = markScale.value
                        scaleY = markScale.value
                    }
                    .shadow(18.dp, RoundedCornerShape(percent = 30))
            )
            Text(
                text = "Linexa",
                style = HavenType.h1.copy(
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold
                ),
                color = h.text,
                modifier = Modifier
                    .padding(top = 28.dp)
                    .graphicsLayer {
                        alpha = wordAlpha.value
                        translationY = wordRise.value.dp.toPx()
                    }
            )
            Text(
                text = stringResource(R.string.intro_splash_tag),
                style = HavenType.eyebrow,
                color = h.text2,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(top = 10.dp)
                    .graphicsLayer {
                        alpha = tagAlpha.value
                        translationY = tagRise.value.dp.toPx()
                    }
            )
        }

        Text(
            text = stringResource(R.string.intro_splash_continue),
            style = HavenType.eyebrow,
            color = h.muted,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 34.dp)
                .graphicsLayer { alpha = tagAlpha.value }
        )
    }
}

// ─────────────────────────── Top bar / story rail ──────────────────────────

@Composable
private fun IntroTopBar(
    pageCount: Int,
    currentPage: Int,
    showSkip: Boolean,
    onLanguage: () -> Unit,
    onSkip: () -> Unit
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .padding(horizontal = HavenDim.screenH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            repeat(pageCount) { index ->
                val fill by animateFloatAsState(
                    targetValue = if (index <= currentPage) 1f else 0f,
                    animationSpec = motions.segmentSpec(),
                    label = "intro-rail-$index"
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(h.surface3 ?: h.surface2)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fill)
                            .height(4.dp)
                            .background(h.primary)
                    )
                }
            }
        }
        HIconGhost(
            iconRes = R.drawable.ic_haven_globe,
            contentDescription = stringResource(R.string.intro_language),
            onClick = onLanguage,
            tint = h.text2,
            small = true
        )
        if (showSkip) {
            val interaction = remember { MutableInteractionSource() }
            Text(
                text = stringResource(R.string.intro_skip),
                style = HavenType.desc.copy(fontWeight = FontWeight.SemiBold),
                color = h.text2,
                modifier = Modifier
                    .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 12.dp)))
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = onSkip
                    )
                    .padding(horizontal = 6.dp, vertical = 8.dp)
            )
        }
    }
}

// ───────────────────────────── Story pages ─────────────────────────────────

@Composable
private fun IntroPageContent(
    page: Int,
    active: Boolean,
    isLast: Boolean,
    onNext: () -> Unit,
    onComplete: (IntroPath) -> Unit
) {
    val meta = IntroPages[page]
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = HavenDim.screenH)
            .padding(bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            when (page) {
                0 -> DistroOrbit(active = active)
                1 -> WorkspaceStack(active = active)
                2 -> TerminalIllustration(active = active)
                else -> TwoPaths(active = active)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .heightIn(min = 150.dp)
                .padding(bottom = 20.dp),
            horizontalAlignment = Alignment.Start
        ) {
            Reveal(active = active, index = 1) {
                Text(
                    text = stringResource(meta.eyebrow).uppercaseIfLatin(),
                    style = HavenType.eyebrow,
                    color = HavenTheme.colors.primary
                )
            }
            Reveal(active = active, index = 2) {
                Text(
                    text = stringResource(meta.title),
                    style = HavenType.h1.copy(fontSize = 30.sp, fontWeight = FontWeight.Bold),
                    color = HavenTheme.colors.text,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
            Reveal(active = active, index = 3) {
                Text(
                    text = stringResource(meta.body),
                    style = HavenType.body.copy(lineHeight = 22.sp),
                    color = HavenTheme.colors.text2,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Reveal(active = active, index = 4) {
                if (isLast) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HButton(
                            label = stringResource(R.string.intro_cta_create),
                            onClick = { onComplete(IntroPath.GUIDED) },
                            block = true
                        )
                        HButton(
                            label = stringResource(R.string.intro_cta_import),
                            onClick = { onComplete(IntroPath.MANUAL) },
                            variant = HavenButtonVariant.SECONDARY,
                            block = true
                        )
                    }
                } else {
                    HButton(
                        label = stringResource(R.string.intro_next),
                        onClick = onNext,
                        block = true,
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_haven_chevron_right),
                                contentDescription = null,
                                tint = HavenTheme.colors.onPrimary,
                                modifier = Modifier
                                    .size(18.dp)
                                    .mirrorInRtl()
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun Reveal(
    active: Boolean,
    index: Int,
    content: @Composable () -> Unit
) {
    val motions = LocalHavenMotions.current
    val reduce = !motions.animationsEnabled
    val delayMs = if (reduce) 0 else 90 + index * 70
    val alpha by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (reduce) 0 else 300,
            delayMillis = if (active) delayMs else 0,
            easing = FastOutSlowInEasing
        ),
        label = "intro-reveal-$index"
    )
    val rise by animateFloatAsState(
        targetValue = if (active || reduce) 0f else 14f,
        animationSpec = tween(
            durationMillis = if (reduce) 0 else 420,
            delayMillis = if (active) delayMs else 0,
            easing = FastOutSlowInEasing
        ),
        label = "intro-rise-$index"
    )
    Box(
        modifier = Modifier.graphicsLayer {
            this.alpha = alpha
            translationY = rise.dp.toPx()
        }
    ) {
        content()
    }
}

/** Uppercase is decoration for Latin only; Persian must keep its own casing. */
private fun String.uppercaseIfLatin(): String =
    if (HavenScript.isArabicScript) this else uppercase()

// ─────────────────────── Illustration 1: distro orbit ──────────────────────

@Composable
private fun DistroOrbit(active: Boolean) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val reduce = !motions.animationsEnabled
    val distros = remember { DistroCatalog.all.take(5) }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val diameter = minOf(maxWidth * 0.86f, maxHeight * 0.94f, 300.dp)
        val radius = (diameter / 2 - 23.dp).coerceAtLeast(0.dp)
        val transition = rememberInfiniteTransition(label = "intro-orbit")
        val spinning by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(26_000, easing = LinearEasing)
            ),
            label = "intro-orbit-turn"
        )
        val angle = if (reduce) 0f else spinning

        Box(
            modifier = Modifier
                .size(diameter)
                .graphicsLayer { alpha = if (active) 1f else 0f }
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val dash = PathEffect.dashPathEffect(
                    floatArrayOf(6.dp.toPx(), 5.dp.toPx())
                )
                drawCircle(
                    color = h.border,
                    radius = size.minDimension / 2 - 18.dp.toPx(),
                    style = Stroke(width = 1.5.dp.toPx(), pathEffect = dash)
                )
                drawCircle(
                    color = h.border,
                    radius = size.minDimension / 2 - 68.dp.toPx(),
                    style = Stroke(width = 1.5.dp.toPx())
                )
            }

            LinexaMarkTile(
                size = 100.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .shadow(12.dp, RoundedCornerShape(percent = 30))
            )

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { rotationZ = angle }
            ) {
                distros.forEachIndexed { index, distro ->
                    val degrees = index * 72f - 90f
                    val radians = Math.toRadians(degrees.toDouble())
                    val x = (cos(radians) * radius.value).toFloat().dp
                    val y = (sin(radians) * radius.value).toFloat().dp
                    OrbitChip(
                        distro = distro,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset(x = x, y = y)
                            .graphicsLayer { rotationZ = -angle }
                    )
                }
            }
        }
    }
}

@Composable
private fun OrbitChip(distro: DistroManifest, modifier: Modifier = Modifier) {
    val h = HavenTheme.colors
    Box(
        modifier = modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(h.surface)
            .border(1.dp, h.border, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        DistroIdentity(
            distroId = distro.id,
            letter = distro.avatarLetter,
            color = distroColor(distro, h.primary),
            size = 30.dp
        )
    }
}

// ───────────────────── Illustration 2: workspace stack ─────────────────────

private data class StackCard(
    val distro: DistroManifest,
    @StringRes val statusRes: Int,
    val statusColor: Color? = null,
    val progress: Float? = null
)

@Composable
private fun WorkspaceStack(active: Boolean) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val reduce = !motions.animationsEnabled
    val cards = remember {
        listOf(
            DistroCatalog.all.firstOrNull { it.id == "ubuntu" },
            DistroCatalog.all.firstOrNull { it.id == "alpine" },
            DistroCatalog.all.firstOrNull { it.id == "archlinux" }
        ).mapNotNull { it }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val width = minOf(maxWidth, 320.dp)
        val cardHeight = 82.dp
        val step = 88.dp
        Box(
            modifier = Modifier
                .width(width)
                .height(cardHeight + step * 2)
        ) {
            cards.forEachIndexed { index, distro ->
                val progress by animateFloatAsState(
                    targetValue = if (active) 1f else 0f,
                    animationSpec = tween(
                        durationMillis = if (reduce) 0 else 520,
                        delayMillis = if (reduce) 0 else 160 + index * 110,
                        easing = FastOutSlowInEasing
                    ),
                    label = "stack-reveal-$index"
                )
                val statusRes = when (index) {
                    0 -> R.string.intro_status_running
                    1 -> R.string.intro_status_stopped
                    else -> R.string.intro_status_installing
                }
                val statusColor = when (index) {
                    0 -> h.primary
                    1 -> h.muted
                    else -> h.amber
                }
                WorkspaceStackCard(
                    distro = distro,
                    status = stringResource(statusRes),
                    statusColor = statusColor,
                    progress = if (index == 2) 0.46f else null,
                    modifier = Modifier
                        .offset(y = step * index)
                        .graphicsLayer {
                            alpha = progress
                            translationY = (1f - progress) * 30.dp.toPx()
                            val s = 0.94f + 0.06f * progress
                            scaleX = s
                            scaleY = s
                        }
                )
            }
        }
    }
}

@Composable
private fun WorkspaceStackCard(
    distro: DistroManifest,
    status: String,
    statusColor: Color,
    progress: Float?,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(82.dp)
            .shadow(14.dp, RoundedCornerShape(HavenDim.rCard))
            .clip(RoundedCornerShape(HavenDim.rCard))
            .background(h.surface)
            .border(1.dp, h.border, RoundedCornerShape(HavenDim.rCard))
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(HavenDim.radius(com.fem.linexa.ui.theme.haven.ShapeRole.GLYPH, 14.dp)))
                .background(h.tint),
            contentAlignment = Alignment.Center
        ) {
            DistroIdentity(
                distroId = distro.id,
                letter = distro.avatarLetter,
                color = distroColor(distro, h.primary),
                size = 30.dp
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = distro.displayName,
                style = HavenType.rowTitle,
                color = h.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${distro.version} · $status",
                style = HavenType.descMono.copy(fontSize = 11.sp),
                color = h.text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
            if (progress != null) {
                HStorageBar(
                    fraction = progress,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
        HDot(color = statusColor, size = 9f, pulsing = statusColor == h.primary)
    }
}

// ──────────────────── Illustration 3: terminal and tiles ───────────────────

private data class TerminalLine(
    val prompt: String?,
    val text: String,
    val dim: Boolean,
    val caret: Boolean
)

@Composable
private fun TerminalIllustration(active: Boolean) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val reduce = !motions.animationsEnabled
    val commandOne = "$ apt install neovim"
    val commandTwo = "$ uname -m"
    val outputOne = stringResource(R.string.intro_terminal_reading_lists)
    val outputTwo = "aarch64"

    var typedOne by remember { mutableStateOf("") }
    var typedTwo by remember { mutableStateOf("") }
    var outputOneVisible by remember { mutableStateOf(false) }
    var outputTwoVisible by remember { mutableStateOf(false) }
    var currentLine by remember { mutableIntStateOf(0) }

    LaunchedEffect(active, reduce) {
        if (!active) return@LaunchedEffect
        typedOne = ""
        typedTwo = ""
        outputOneVisible = false
        outputTwoVisible = false
        currentLine = 0
        if (reduce) {
            typedOne = commandOne
            outputOneVisible = true
            typedTwo = commandTwo
            outputTwoVisible = true
            currentLine = 3
            return@LaunchedEffect
        }
        while (true) {
            for (i in commandOne.indices) {
                typedOne = commandOne.take(i + 1)
                delay(42)
            }
            delay(200)
            outputOneVisible = true
            currentLine = 1
            delay(620)
            currentLine = 2
            for (i in commandTwo.indices) {
                typedTwo = commandTwo.take(i + 1)
                delay(42)
            }
            delay(200)
            outputTwoVisible = true
            currentLine = 3
            delay(2600)
            typedOne = ""
            typedTwo = ""
            outputOneVisible = false
            outputTwoVisible = false
            currentLine = 0
        }
    }

    val lines = listOf(
        TerminalLine("$", typedOne, dim = false, caret = currentLine == 0),
        TerminalLine(null, outputOne, dim = true, caret = currentLine == 1),
        TerminalLine("$", typedTwo, dim = false, caret = currentLine == 2),
        TerminalLine(null, outputTwo, dim = true, caret = currentLine == 3)
    )

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val width = minOf(maxWidth, 340.dp)
        Column(
            modifier = Modifier.width(width),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(176.dp)
                    .shadow(18.dp, RoundedCornerShape(HavenDim.rCard))
                    .clip(RoundedCornerShape(HavenDim.rCard))
                    .background(h.term)
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(3) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(h.termText.copy(alpha = 0.14f))
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    lines.forEach { line ->
                        TerminalRow(line, h)
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TerminalTile(
                    iconRes = R.drawable.ic_custom_terminal,
                    label = stringResource(R.string.intro_tile_terminal),
                    modifier = Modifier.weight(1f)
                )
                TerminalTile(
                    iconRes = R.drawable.ic_custom_desktop,
                    label = stringResource(R.string.intro_tile_desktop),
                    modifier = Modifier.weight(1f)
                )
                TerminalTile(
                    iconRes = R.drawable.ic_custom_folder,
                    label = stringResource(R.string.intro_tile_files),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun TerminalRow(line: TerminalLine, h: com.fem.linexa.ui.theme.haven.HavenColors) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (line.prompt != null) {
            Text(
                text = line.prompt,
                style = HavenType.term.copy(fontSize = 13.sp, lineHeight = 20.sp),
                color = h.termPrompt
            )
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = line.text,
            style = HavenType.term.copy(fontSize = 13.sp, lineHeight = 20.sp),
            color = if (line.dim) h.termDim else h.termText
        )
        if (line.caret) {
            TerminalCaret()
        }
    }
}

@Composable
private fun TerminalCaret() {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val reduce = !motions.animationsEnabled
    val alpha by animateFloatAsState(
        targetValue = if (reduce) 0.8f else 1f,
        animationSpec = tween(1),
        label = "caret-base"
    )
    if (reduce) {
        Box(
            Modifier
                .padding(start = 2.dp)
                .width(8.dp)
                .height(15.dp)
                .background(h.termPrompt.copy(alpha = alpha))
        )
    } else {
        val transition = rememberInfiniteTransition(label = "caret")
        val blink by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0f,
            animationSpec = infiniteRepeatable(
                animation = tween(500, easing = LinearEasing),
                repeatMode = androidx.compose.animation.core.RepeatMode.Reverse
            ),
            label = "caret-blink"
        )
        Box(
            Modifier
                .padding(start = 2.dp)
                .width(8.dp)
                .height(15.dp)
                .background(h.termPrompt.copy(alpha = blink))
        )
    }
}

@Composable
private fun TerminalTile(
    iconRes: Int,
    label: String,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(HavenDim.rBtn))
            .background(h.surface)
            .border(1.dp, h.border, RoundedCornerShape(HavenDim.rBtn))
            .padding(vertical = 11.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = h.primary,
            modifier = Modifier.size(22.dp)
        )
        Text(
            text = label,
            style = HavenType.small.copy(fontWeight = FontWeight.SemiBold),
            color = h.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// ───────────────────── Illustration 4: the two paths ───────────────────────

@Composable
private fun TwoPaths(active: Boolean) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val reduce = !motions.animationsEnabled

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val width = minOf(maxWidth, 340.dp)
        Column(
            modifier = Modifier.width(width),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val mini by animateFloatAsState(
                targetValue = if (active) 1f else 0f,
                animationSpec = tween(if (reduce) 0 else 420),
                label = "paths-mini"
            )
            LinexaMarkTile(
                size = 60.dp,
                modifier = Modifier
                    .graphicsLayer {
                        alpha = mini
                        val s = 0.9f + 0.1f * mini
                        scaleX = s
                        scaleY = s
                    }
            )
            PathCard(
                highlighted = true,
                iconRes = R.drawable.ic_haven_star,
                title = stringResource(R.string.intro_guided_title),
                body = stringResource(R.string.intro_guided_body),
                reveal = revealFor(active, 1, reduce)
            )
            PathCard(
                highlighted = false,
                iconRes = R.drawable.ic_haven_sliders,
                title = stringResource(R.string.intro_manual_title),
                body = stringResource(R.string.intro_manual_body),
                reveal = revealFor(active, 2, reduce)
            )
        }
    }
}

@Composable
private fun revealFor(active: Boolean, index: Int, reduce: Boolean): Float {
    val value by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (reduce) 0 else 420,
            delayMillis = if (reduce) 0 else 90 + index * 90,
            easing = FastOutSlowInEasing
        ),
        label = "path-reveal-$index"
    )
    return value
}

@Composable
private fun PathCard(
    highlighted: Boolean,
    iconRes: Int,
    title: String,
    body: String,
    reveal: Float
) {
    val h = HavenTheme.colors
    val shape = RoundedCornerShape(HavenDim.rCard)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = reveal
                translationY = (1f - reveal) * 14.dp.toPx()
            }
            .clip(shape)
            .background(if (highlighted) h.tint else h.surface)
            .then(if (highlighted) Modifier else Modifier.border(1.dp, h.border, shape))
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(HavenDim.radius(com.fem.linexa.ui.theme.haven.ShapeRole.GLYPH, 14.dp)))
                .background(if (highlighted) h.primary else h.surface2),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (highlighted) h.onPrimary else h.text2,
                modifier = Modifier.size(22.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = HavenType.rowTitle,
                color = h.text
            )
            Text(
                text = body,
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 3.dp)
            )
        }
    }
}

// ───────────────────────────── Shared bits ─────────────────────────────────

@Composable
private fun LinexaMarkTile(size: Dp, modifier: Modifier = Modifier) {
    val h = HavenTheme.colors
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(percent = 30))
            .background(h.term),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(R.drawable.ic_linexa_logo),
            contentDescription = null,
            modifier = Modifier.fillMaxSize()
        )
    }
}

private fun distroColor(distro: DistroManifest, fallback: Color): Color =
    try {
        Color(android.graphics.Color.parseColor(distro.avatarColorHex))
    } catch (_: IllegalArgumentException) {
        fallback
    }
