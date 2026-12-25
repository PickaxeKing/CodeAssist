package dev.ide.ui.screens

import dev.ide.ui.generated.resources.expand
import dev.ide.ui.generated.resources.collapse
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import dev.ide.ui.backend.UiVersionConflict
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiDepKind
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.components.Chip
import dev.ide.ui.components.CaDropdownMenu
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.add
import dev.ide.ui.generated.resources.close
import dev.ide.ui.generated.resources.dep_change_configuration
import dev.ide.ui.generated.resources.dep_remove
import dev.ide.ui.generated.resources.dep_couldnt_resolve_tooltip
import dev.ide.ui.generated.resources.dep_cycle_shown_above
import dev.ide.ui.generated.resources.dep_edit_dependency
import dev.ide.ui.generated.resources.dep_exclude_named
import dev.ide.ui.generated.resources.dep_excluded
import dev.ide.ui.generated.resources.dep_incompatible
import dev.ide.ui.generated.resources.dep_more_actions
import dev.ide.ui.generated.resources.dep_not_resolved
import dev.ide.ui.generated.resources.dep_options_excluded
import dev.ide.ui.generated.resources.dep_remove_exclusion
import dev.ide.ui.generated.resources.dep_subtitle_local_aar
import dev.ide.ui.generated.resources.dep_subtitle_local_jar
import dev.ide.ui.generated.resources.dep_subtitle_module
import dev.ide.ui.generated.resources.dep_subtitle_platform
import dev.ide.ui.generated.resources.dep_transitive
import dev.ide.ui.generated.resources.dep_unresolved
import org.jetbrains.compose.resources.stringResource

// One dependency as a row: declared, resolved, in the tree or in the graph, with its menu.

internal fun LazyListScope.treeRows(
    root: UiDependencyNode,
    node: UiDependencyNode,
    nodesByCoord: Map<String, UiDependencyNode>,
    depth: Int,
    ancestors: List<String>,
    expanded: SnapshotStateMap<String, Boolean>,
    codeFont: FontFamily,
    realConflicts: Map<String, UiVersionConflict>,
    onRemove: (() -> Unit)?,
    onExcludeTransitive: (root: UiDependencyNode, transitive: UiDependencyNode) -> Unit,
) {
    val key = (ancestors + node.coordinate).joinToString(">")
    val cycle = node.coordinate in ancestors
    val children = if (cycle) emptyList() else node.children.mapNotNull { nodesByCoord[it] }
    val isOpen = expanded[key] == true
    // A transitive (depth > 0) row can be excluded from its declared root; the root itself uses remove instead.
    val onExclude: (() -> Unit)? = if (depth > 0 && root.excludable()) ({ onExcludeTransitive(root, node) }) else null
    item(key) {
        Box(Modifier.animateItem()) {
            DependencyRow(node, codeFont, depth = depth, expandable = children.isNotEmpty(), expanded = isOpen,
                onToggle = { expanded[key] = !isOpen }, onRemove = onRemove, cycle = cycle,
                conflict = realConflicts["${node.group}:${node.name}"], onExclude = onExclude)
        }
    }
    if (isOpen) children.forEach { child -> treeRows(root, child, nodesByCoord, depth + 1, ancestors + node.coordinate, expanded, codeFont, realConflicts, null, onExcludeTransitive) }
}

@Composable
internal fun GraphRow(node: UiDependencyNode, nodesByCoord: Map<String, UiDependencyNode>, codeFont: FontFamily, conflict: UiVersionConflict?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DepBadge(node)
            Box(Modifier.weight(1f, fill = false)) { Column { DepPrimary(node, codeFont, dimmed = !node.declared); DepSubtitle(node) } }
            if (node.declared) node.variant?.let { VariantBadge(it) }
            if (node.declared) node.scope?.takeIf { it != "platform" }?.let { ScopeBadge(it) }
            conflict?.let { ConflictBadge(it) }
        }
        if (node.children.isNotEmpty()) {
            Row(Modifier.padding(start = 30.dp, top = 3.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(CaIcons.arrowRight, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline)
                node.children.forEach { c ->
                    val child = nodesByCoord[c]
                    Chip(child?.let { "${it.name}:${it.version}" } ?: c.substringBeforeLast(':'), fill = MaterialTheme.colorScheme.surfaceContainerHigh, textColor = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun DependencyRow(
    node: UiDependencyNode,
    codeFont: FontFamily,
    depth: Int,
    expandable: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRemove: (() -> Unit)?,
    cycle: Boolean = false,
    unresolved: Boolean = false,
    conflict: UiVersionConflict? = null,
    onEdit: (() -> Unit)? = null,
    onExclude: (() -> Unit)? = null,
) {
    // The row is the target: tapping it edits the dependency (Material list-item behaviour), and a row with
    // nothing to edit expands instead. Expanding an editable row is the caret's own job, with a full-size target.
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(enabled = onEdit != null || expandable, onClick = { if (onEdit != null) onEdit() else onToggle() })
            .padding(start = (4 + depth * 18).dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(ROW_LEAD_TARGET).clip(CircleShape).clickable(enabled = expandable, onClick = onToggle),
            contentAlignment = Alignment.Center,
        ) {
            if (expandable) Icon(
                if (expanded) CaIcons.caretDown else CaIcons.caretRight,
                stringResource(if (expanded) Res.string.collapse else Res.string.expand),
                Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline,
            )
        }
        DepBadge(node)
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            DepPrimary(node, codeFont, dimmed = unresolved)
            when {
                unresolved -> Text(stringResource(Res.string.dep_not_resolved), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                !node.compatible && node.incompatibleReason != null ->
                    Text(node.incompatibleReason!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                cycle -> Text(stringResource(Res.string.dep_cycle_shown_above), color = Ide.colors.warning, style = MaterialTheme.typography.labelSmall)
                // The configuration in words beside what the dependency is ("local jar · compileOnly"), where it
                // used to be a one-letter badge to decode.
                else -> DepSubtitle(node, withScope = true)
            }
        }
        node.variant?.let { VariantBadge(it) }
        // No "excludes N" summary chip here — excluded entries show as their own rows (with an "excluded"
        // pill) when the dependency is expanded.
        if (unresolved) WithTooltip(stringResource(Res.string.dep_couldnt_resolve_tooltip)) { Icon(CaIcons.error, stringResource(Res.string.dep_unresolved), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error) }
        conflict?.let { ConflictBadge(it) }
        if (!node.compatible) Icon(CaIcons.warning, stringResource(Res.string.dep_incompatible), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
        // The row's other actions behind one overflow menu, the destructive one last and in the error colour.
        val actions = buildList {
            if (onEdit != null) add(RowMenuItem(stringResource(if (node.local) Res.string.dep_change_configuration else Res.string.dep_edit_dependency), CaIcons.gear, onClick = onEdit))
            if (onExclude != null) add(RowMenuItem(stringResource(Res.string.dep_exclude_named, node.name), CaIcons.close, onClick = onExclude))
            if (onRemove != null) add(RowMenuItem(stringResource(Res.string.dep_remove), CaIcons.trash, destructive = true, onClick = onRemove))
        }
        if (actions.isNotEmpty()) RowMenu(stringResource(Res.string.dep_more_actions, node.name), actions)
        else Spacer(Modifier.width(8.dp))
    }
}

/** The leading slot of a dependency row: the caret's touch target, kept on every row so badges line up. */
private val ROW_LEAD_TARGET = 40.dp

/** Where a nested row's badge starts: under its parent's, one step in. */
private fun nestedStart(depth: Int) = (4 + 40 + 8 + depth * 18).dp

@Composable
internal fun TransitiveRow(node: UiDependencyNode, codeFont: FontFamily, depth: Int, onExclude: ((UiDependencyNode) -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).padding(start = nestedStart(depth), end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DepBadge(node, small = true)
        Column(Modifier.weight(1f)) {
            DepPrimary(node, codeFont, dimmed = true)
            DepSubtitle(node)
        }
        Text(stringResource(Res.string.dep_transitive), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
        if (onExclude != null) RowActionMenu(stringResource(Res.string.dep_more_actions, node.name), stringResource(Res.string.dep_exclude_named, node.name), CaIcons.close) { onExclude(node) }
    }
}

/** A directly-declared Maven library (jar/aar) whose transitives can carry exclusions. */
internal fun UiDependencyNode.excludable(): Boolean = (kind == UiDepKind.Jar || kind == UiDepKind.Aar) && !local

/** An excluded entry (group:name) under a declared dependency: dimmed, tagged "excluded", re-includable. */
@Composable
internal fun ExcludedRow(exclusion: String, codeFont: FontFamily, onRemoveExclusion: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).padding(start = nestedStart(1), end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(CaIcons.close, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.outline)
        Text(exclusion, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Chip(stringResource(Res.string.dep_excluded), fill = MaterialTheme.colorScheme.surfaceContainerHigh, textColor = MaterialTheme.colorScheme.onSurfaceVariant)
        RowActionMenu(stringResource(Res.string.dep_options_excluded, exclusion), stringResource(Res.string.dep_remove_exclusion), CaIcons.plus, onRemoveExclusion)
    }
}

/** One entry of a row's overflow menu; a [destructive] one is drawn in the error colour. */
private class RowMenuItem(val label: String, val icon: ImageVector, val destructive: Boolean = false, val onClick: () -> Unit)

/** A row's overflow (⋮) menu with a single action item (e.g. "Exclude" / "Remove exclusion"). */
@Composable
private fun RowActionMenu(contentDesc: String, itemLabel: String, itemIcon: ImageVector, onClick: () -> Unit) =
    RowMenu(contentDesc, listOf(RowMenuItem(itemLabel, itemIcon, onClick = onClick)))

/** A row's overflow (⋮) menu: [items] in order, each closing the menu as it runs. */
@Composable
private fun RowMenu(contentDesc: String, items: List<RowMenuItem>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButtonCa(CaIcons.moreVert, contentDesc, onClick = { open = true }, boxSize = 40, iconSize = 20, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item ->
                val color = if (item.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                DropdownMenuItem(
                    text = { Text(item.label, color = color, style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(item.icon, null, Modifier.size(16.dp), tint = if (item.destructive) color else MaterialTheme.colorScheme.onSurfaceVariant) },
                    onClick = { open = false; item.onClick() },
                )
            }
        }
    }
}

@Composable
internal fun Empty(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun EmptyRow(text: String) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * A dependency's identity, laid out for readability instead of one run-on `group:name:version` string:
 * the artifact **name** reads first (bold for a declared root, dimmed for a transitive), the **version**
 * sits beside it as a subtle monospace tag, and the **group** (or a "module"/"local"/"BOM" descriptor)
 * is the dimmed subtitle on the line below ([DepSubtitle]).
 */
@Composable
private fun DepPrimary(node: UiDependencyNode, codeFont: FontFamily, dimmed: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            primaryName(node),
            color = if (!node.compatible) MaterialTheme.colorScheme.error else if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
            fontWeight = if (node.declared) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        if (node.version.isNotEmpty()) VersionTag(node.version, codeFont)
    }
}

@Composable
private fun DepSubtitle(node: UiDependencyNode, withScope: Boolean = false) {
    val scope = node.scope?.takeIf { withScope && it != "platform" }
    val text = listOfNotNull(depSubtitle(node), scope).joinToString(" · ").ifEmpty { null }
    text?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/** The dimmed subtitle text: a localized kind descriptor, the Maven group, or null. */
@Composable
internal fun depSubtitle(node: UiDependencyNode): String? = when {
    node.kind == UiDepKind.Module -> stringResource(Res.string.dep_subtitle_module)
    node.kind == UiDepKind.Platform -> node.group.ifEmpty { stringResource(Res.string.dep_subtitle_platform) }
    node.local -> if (node.kind == UiDepKind.Aar) stringResource(Res.string.dep_subtitle_local_aar) else stringResource(Res.string.dep_subtitle_local_jar)
    node.group.isNotEmpty() -> node.group
    else -> null
}

/** A small, dimmed monospace tag for a dependency's version, kept visually separate from its name. */
@Composable
internal fun VersionTag(version: String, codeFont: FontFamily) {
    Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.xs)).padding(horizontal = 6.dp, vertical = 1.dp)) {
        Text(version, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall.copy(fontFamily = codeFont),
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

/** The primary label: a module reads as `:name`; everything else by its artifact/file name. */
private fun primaryName(node: UiDependencyNode): String =
    if (node.kind == UiDepKind.Module) ":${node.name}" else node.name
