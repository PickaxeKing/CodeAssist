package dev.ide.ui.screens

import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import dev.ide.ui.backend.UiVersionConflict
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiDepKind
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Motion
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.dep_conflicts_to_review
import dev.ide.ui.generated.resources.dep_extra_auto_resolved
import dev.ide.ui.generated.resources.dep_variant_only_tooltip
import dev.ide.ui.generated.resources.dep_version_conflict
import dev.ide.ui.generated.resources.dep_version_conflict_tooltip
import dev.ide.ui.generated.resources.dep_versions_auto_resolved
import dev.ide.ui.pluralStringResource
import org.jetbrains.compose.resources.stringResource

// The small marks on a dependency (scope, variant, conflict) and the banner that sums the conflicts up.

@Composable
internal fun DepBadge(node: UiDependencyNode, small: Boolean = false) {
    val (letter, color) = when (node.kind) {
        UiDepKind.Jar -> "J" to Ide.colors.warning
        UiDepKind.Aar -> "A" to Ide.colors.run
        UiDepKind.Module -> "M" to MaterialTheme.colorScheme.primary
        UiDepKind.Sdk -> "S" to Ide.colors.info
        UiDepKind.Platform -> "B" to Ide.colors.info   // a BOM (bill of materials) — version source, no artifact
    }
    LetterBox(letter, if (node.compatible) color else MaterialTheme.colorScheme.error, size = if (small) 16 else 20)
}

@Composable
internal fun LetterBox(letter: String, color: Color, size: Int = 20) {
    Box(Modifier.size(size.dp).background(color.copy(alpha = 0.18f), RoundedCornerShape(Ca.radius.xs)), contentAlignment = Alignment.Center) {
        Text(letter, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
    }
}

// ---- scope + conflict indicators (compact, icon-first; full text on hover/long-press) -----------

/** The compact representation of a dependency scope: a single letter + the full name (for the tooltip). */
private enum class ScopeStyle(val letter: String, val full: String) {
    IMPLEMENTATION("I", "implementation"), API("A", "api"), COMPILE_ONLY("C", "compileOnly"),
    RUNTIME_ONLY("R", "runtimeOnly"), TEST("T", "testImplementation"), OTHER("·", "")
}

private fun scopeStyle(scope: String): ScopeStyle = when (scope.lowercase().replace("_", "").replace("-", "")) {
    "api" -> ScopeStyle.API
    "compileonly" -> ScopeStyle.COMPILE_ONLY
    "runtimeonly" -> ScopeStyle.RUNTIME_ONLY
    "testimplementation", "test" -> ScopeStyle.TEST
    "implementation" -> ScopeStyle.IMPLEMENTATION
    else -> ScopeStyle.OTHER
}

/** A scope shown as a color-coded letter badge (`I`/`A`/`C`/`R`/`T`) — the full name is the tooltip. Round
 *  (vs. the square kind badge) so the two never read as the same thing on one row. */
@Composable
internal fun ScopeBadge(scope: String) {
    val style = scopeStyle(scope)
    val color = when (style) {
        ScopeStyle.API -> Ide.colors.run                 // exported (api) — like a module's compile surface
        ScopeStyle.IMPLEMENTATION -> MaterialTheme.colorScheme.primary
        ScopeStyle.COMPILE_ONLY -> Ide.colors.info
        ScopeStyle.RUNTIME_ONLY -> Ide.colors.warning
        ScopeStyle.TEST -> MaterialTheme.colorScheme.outline
        ScopeStyle.OTHER -> MaterialTheme.colorScheme.outline
    }
    WithTooltip(style.full.ifEmpty { scope }) {
        Box(Modifier.size(18.dp).background(color.copy(alpha = 0.18f), RoundedCornerShape(Ca.radius.pill)), contentAlignment = Alignment.Center) {
            Text(style.letter, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        }
    }
}

/** A small pill marking a declared dependency as scoped to one build variant (e.g. `debug`). */
@Composable
internal fun VariantBadge(variant: String) {
    WithTooltip(stringResource(Res.string.dep_variant_only_tooltip, variant)) {
        Box(
            Modifier.background(MaterialTheme.colorScheme.outline.copy(alpha = 0.14f), RoundedCornerShape(Ca.radius.pill))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(variant, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

/** A conflict that's worth flagging on the row: a warning glyph; the requested→chosen detail is the tooltip. */
@Composable
internal fun ConflictBadge(conflict: UiVersionConflict) {
    WithTooltip(stringResource(Res.string.dep_version_conflict_tooltip, conflict.requested.joinToString(" vs "), conflict.chosen)) {
        Icon(CaIcons.warning, stringResource(Res.string.dep_version_conflict), Modifier.size(16.dp), tint = Ide.colors.warning)
    }
}

/** A version conflict worth surfacing per-row: the requested versions span more than one MAJOR version
 *  (semver-incompatible). A pure patch/minor difference is resolved newest-wins with no risk, so it's only
 *  counted in the summary, never painted on the row. */
internal fun isRealConflict(c: UiVersionConflict): Boolean =
    c.requested.mapNotNull(::majorOf).toSet().size > 1

/** The leading numeric (major) component of a Maven version, or null when it doesn't start with a number. */
private fun majorOf(v: String): Int? =
    v.trimStart('v', 'V', '[', '(', ' ').takeWhile { it.isDigit() }.toIntOrNull()

/** Wrap [content] with a hover (desktop) / long-press (touch) tooltip showing [text]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WithTooltip(text: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(text, style = MaterialTheme.typography.labelSmall) } },
        state = rememberTooltipState(),
    ) { content() }
}

/**
 * A quiet, collapsible summary of version conflicts. Real (major-version) clashes are listed for review
 * and the banner opens by default; when every clash is a benign newest-wins difference it stays a single
 * muted, collapsed line so it never floods the list. [realArtifacts] are the `group:name`s of real clashes.
 */
@Composable
internal fun ConflictSummaryBanner(conflicts: List<UiVersionConflict>, realArtifacts: Set<String>, codeFont: FontFamily, modifier: Modifier = Modifier) {
    val real = conflicts.filter { it.artifact in realArtifacts }
    val benign = conflicts.filterNot { it.artifact in realArtifacts }
    // Collapsed until asked for. This used to open itself whenever any requested versions spanned a major
    // version, which nags on a project that resolves and builds perfectly well — newest-wins is the
    // normal, correct outcome. The count stays visible; the detail is one tap away.
    var open by remember(conflicts) { mutableStateOf(false) }
    val color = if (real.isNotEmpty()) Ide.colors.warning else MaterialTheme.colorScheme.outline
    val title = if (real.isNotEmpty()) pluralStringResource(Res.plurals.dep_conflicts_to_review, real.size, real.size)
        else pluralStringResource(Res.plurals.dep_versions_auto_resolved, benign.size, benign.size)
    Column(
        modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
            .background(color.copy(alpha = 0.10f), RoundedCornerShape(Ca.radius.md))
            .border(1.dp, color.copy(alpha = 0.3f), RoundedCornerShape(Ca.radius.md)),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(remember { MutableInteractionSource() }, null) { open = !open }.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(if (real.isNotEmpty()) CaIcons.warning else CaIcons.info, null, Modifier.size(16.dp), tint = color)
            Text(title, color = color, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (real.isNotEmpty() && benign.isNotEmpty()) Text(stringResource(Res.string.dep_extra_auto_resolved, benign.size), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
            Icon(if (open) CaIcons.chevronUp else CaIcons.chevronDown, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.outline)
        }
        AnimatedVisibility(open, enter = expandVertically(tween(Motion.FAST)) + fadeIn(), exit = shrinkVertically(tween(Motion.FAST)) + fadeOut()) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                real.forEach { ConflictLine(it, codeFont, highlight = true) }
                benign.forEach { ConflictLine(it, codeFont, highlight = false) }
            }
        }
    }
}

@Composable
private fun ConflictLine(c: UiVersionConflict, codeFont: FontFamily, highlight: Boolean) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (highlight) Icon(CaIcons.warning, null, Modifier.size(12.dp).padding(top = 2.dp), tint = Ide.colors.warning)
        Column {
            Text(c.artifact, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${c.requested.joinToString(", ")} → ${c.chosen}", color = if (highlight) Ide.colors.warning else MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = codeFont), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun BannerCard(icon: ImageVector, color: Color, title: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
            .background(color.copy(alpha = 0.10f), RoundedCornerShape(Ca.radius.md))
            .border(1.dp, color.copy(alpha = 0.3f), RoundedCornerShape(Ca.radius.md)).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(16.dp), tint = color)
            Text(title, color = color, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(4.dp))
        content()
    }
}
