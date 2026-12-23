package com.fem.linexa.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.domain.whatsnew.ChangeCategory
import com.fem.linexa.domain.whatsnew.ReleaseDateLabel
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HCatChip
import com.fem.linexa.ui.components.haven.HCatKindOf
import com.fem.linexa.ui.components.haven.HChevron
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HPill
import com.fem.linexa.ui.components.haven.HTopBar
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HavenScreen
import com.fem.linexa.ui.components.haven.havenPressScale
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.HavenTheme

/**
 * Settings → What's New: every catalog release, newest first, with a pushed
 * inline detail view for one change. One route, two states (list and detail)
 * kept in `rememberSaveable`, so system back from a detail returns to the
 * list and back from the list returns to Settings with its scroll intact.
 */
@Composable
fun WhatsNewScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val releases = whatsNewReleases()
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = remember(selectedKey, releases) {
        selectedKey?.let { key ->
            val versionCode = key.substringBefore(':').toIntOrNull()
            val entryIndex = key.substringAfter(':', "").toIntOrNull()
            val release = releases.firstOrNull { it.notes.versionCode == versionCode }
            val entry = entryIndex?.let { release?.entries?.getOrNull(it) }
            if (release != null && entry != null) release to entry else null
        }
    }
    val detail = selected

    BackHandler(enabled = detail != null) {
        selectedKey = null
    }

    HavenScreen(modifier = modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            HTopBar(
                title = stringResource(R.string.whats_new_title),
                onBack = {
                    if (detail != null) selectedKey = null else onBack()
                },
                backContentDescription = stringResource(R.string.common_back)
            )
            if (detail == null) {
                WhatsNewList(
                    releases = releases,
                    onSelect = { versionCode, entryIndex ->
                        selectedKey = "$versionCode:$entryIndex"
                    },
                    modifier = Modifier.weight(1f)
                )
            } else {
                WhatsNewDetail(
                    release = detail.first,
                    entry = detail.second,
                    onGotIt = { selectedKey = null },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun WhatsNewList(
    releases: List<WhatsNewRelease>,
    onSelect: (versionCode: Int, entryIndex: Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val locale = LocalConfiguration.current.locales[0]
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(bottom = 36.dp)
    ) {
        items(releases.size, key = { index -> "release-${releases[index].notes.versionCode}" }) { releaseIndex ->
            val release = releases[releaseIndex]
            val notes = release.notes
            val dateLabel = ReleaseDateLabel.format(notes.releaseDate, locale)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = HavenDim.screenH)
                    .padding(top = if (releaseIndex == 0) 6.dp else 14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = notes.versionName,
                            style = HavenType.title.copy(fontWeight = FontWeight.SemiBold),
                            color = HavenTheme.colors.text
                        )
                        if (dateLabel != null) {
                            Text(
                                text = stringResource(R.string.whats_new_released, dateLabel),
                                style = HavenType.desc,
                                color = HavenTheme.colors.text2,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    if (notes.isBeta) {
                        HPill(
                            text = stringResource(R.string.whats_new_beta),
                            color = HavenTheme.colors.amber,
                            container = HavenTheme.colors.amberTint,
                            withDot = false,
                            compact = true
                        )
                    }
                }
                HCard(
                    tight = true,
                    modifier = Modifier.padding(top = 10.dp)
                ) {
                    release.entries.forEachIndexed { entryIndex, entry ->
                        if (entryIndex > 0) HHairline()
                        WhatsNewEntryRow(
                            entry = entry,
                            onClick = { onSelect(notes.versionCode, entryIndex) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WhatsNewEntryRow(
    entry: WhatsNewEntry,
    onClick: () -> Unit
) {
    val h = HavenTheme.colors
    val (tileBg, iconTint) = whatsNewCategoryColors(entry.category)
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = HavenDim.rowMin)
            .havenPressScale(interaction)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = onClick
            )
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(HavenDim.rTile))
                .background(tileBg),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(whatsNewArtIcon(entry.art)),
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.title,
                style = HavenType.rowTitle,
                color = h.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!entry.body.isNullOrBlank()) {
                Text(
                    text = entry.body,
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 3.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        HChevron()
    }
}

@Composable
private fun WhatsNewDetail(
    release: WhatsNewRelease,
    entry: WhatsNewEntry,
    onGotIt: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val locale = LocalConfiguration.current.locales[0]
    val dateLabel = ReleaseDateLabel.format(release.notes.releaseDate, locale)
    val (tileBg, iconTint) = whatsNewCategoryColors(entry.category)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = HavenDim.screenH)
            .padding(bottom = 36.dp)
    ) {
        WhatsNewArtwork(
            art = entry.art,
            tileBg = tileBg,
            iconTint = iconTint,
            modifier = Modifier.padding(top = 6.dp)
        )

        Row(
            modifier = Modifier.padding(top = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            HCatChip(kind = HCatKindOf(entry.category))
            if (dateLabel != null) {
                Text(
                    text = stringResource(R.string.whats_new_released, dateLabel),
                    style = HavenType.desc,
                    color = h.text2
                )
            }
        }

        Text(
            text = entry.title,
            style = HavenType.h3,
            color = h.text,
            modifier = Modifier.padding(top = 12.dp)
        )

        if (!entry.body.isNullOrBlank()) {
            Text(
                text = entry.body,
                style = HavenType.body,
                color = h.text2,
                modifier = Modifier.padding(top = 10.dp)
            )
        }

        HCard(
            tight = true,
            modifier = Modifier.padding(top = 20.dp)
        ) {
            release.entries.forEachIndexed { index, item ->
                if (index > 0) HHairline()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_haven_check),
                        contentDescription = null,
                        tint = h.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = item.title,
                        style = HavenType.desc.copy(
                            fontWeight = if (item == entry) FontWeight.SemiBold else FontWeight.Normal
                        ),
                        color = if (item == entry) h.text else h.text2,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        HButton(
            label = stringResource(R.string.whats_new_got_it),
            onClick = onGotIt,
            modifier = Modifier.padding(top = 22.dp),
            variant = HavenButtonVariant.PRIMARY,
            block = true
        )
    }
}

@Composable
private fun WhatsNewArtwork(
    art: WhatsNewArt,
    tileBg: Color,
    iconTint: Color,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(196.dp)
            .clip(RoundedCornerShape(HavenDim.rCard))
            .background(h.surface2),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val step = 18.dp.toPx()
            val dotRadius = 1.25.dp.toPx()
            val dotColor = iconTint.copy(alpha = if (h.isDark) 0.28f else 0.22f)
            var y = step / 2f
            while (y < size.height) {
                var x = step / 2f
                while (x < size.width) {
                    drawCircle(
                        color = dotColor,
                        radius = dotRadius,
                        center = Offset(x, y)
                    )
                    x += step
                }
                y += step
            }
        }
        Box(
            modifier = Modifier
                .size(112.dp)
                .clip(CircleShape)
                .background(h.bg.copy(alpha = 0.55f))
        )
        Box(
            modifier = Modifier
                .size(76.dp)
                .clip(RoundedCornerShape(HavenDim.rTile))
                .background(tileBg),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(whatsNewArtIcon(art)),
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(38.dp)
            )
        }
    }
}

@Composable
private fun whatsNewCategoryColors(category: ChangeCategory): Pair<Color, Color> {
    val h = HavenTheme.colors
    return when (category) {
        ChangeCategory.NEW -> h.tint to h.primary
        ChangeCategory.IMPROVED,
        ChangeCategory.PERFORMANCE -> h.blueTint to h.blue
        ChangeCategory.FIXED -> h.amberTint to h.amber
        ChangeCategory.CHANGED ->
            (if (h.isDark) Color.White.copy(alpha = 0.07f) else Color(0xFFECEAE5)) to h.text2
    }
}

private fun whatsNewArtIcon(art: WhatsNewArt): Int = when (art) {
    WhatsNewArt.UPDATE -> R.drawable.ic_haven_refresh
    WhatsNewArt.SIZE -> R.drawable.ic_haven_box
    WhatsNewArt.LANGUAGE -> R.drawable.ic_haven_globe
    WhatsNewArt.SPEED -> R.drawable.ic_haven_activity
    WhatsNewArt.TERMINAL -> R.drawable.ic_haven_terminal
    WhatsNewArt.GENERIC -> R.drawable.ic_haven_star
}
