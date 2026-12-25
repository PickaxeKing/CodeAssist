package dev.ide.ui.screens

import dev.ide.ui.distinctKeys
import dev.ide.ui.itemsIndexedKeyed
import dev.ide.ui.itemsKeyed
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import dev.ide.ui.backend.UiVersionConflict
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.DepsResolveState
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiDepKind
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.backend.UiModuleDeps
import dev.ide.ui.components.BottomSheet
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.components.DropdownOverlay
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.components.LinearProgressIndicator
import dev.ide.ui.components.PrimaryButton
import dev.ide.ui.components.entranceSlideUp
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Motion
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.add
import dev.ide.ui.generated.resources.dep_cycles
import dev.ide.ui.generated.resources.dep_declared
import dev.ide.ui.generated.resources.dep_downloading_artifacts
import dev.ide.ui.generated.resources.dep_empty_count
import dev.ide.ui.generated.resources.dep_graph
import dev.ide.ui.generated.resources.dep_load_failed
import dev.ide.ui.generated.resources.dep_none_declared
import dev.ide.ui.generated.resources.dep_nothing_resolved
import dev.ide.ui.generated.resources.dep_re_resolve
import dev.ide.ui.generated.resources.dep_repositories
import dev.ide.ui.generated.resources.dep_resolved
import dev.ide.ui.generated.resources.dep_resolving
import dev.ide.ui.generated.resources.dep_resolving_dependencies
import dev.ide.ui.generated.resources.dep_tree
import dev.ide.ui.generated.resources.dep_unresolved_count
import dev.ide.ui.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
private fun DepTab.label(): String = when (this) {
    DepTab.Declared -> stringResource(Res.string.dep_declared)
    DepTab.Resolved -> stringResource(Res.string.dep_resolved)
}

@Composable
private fun DepView.label(): String = when (this) {
    DepView.Tree -> stringResource(Res.string.dep_tree)
    DepView.Graph -> stringResource(Res.string.dep_graph)
}

/** Width at/above which the screen uses the desktop two-pane layout (module list pane + content). */
private val DEPS_EXPANDED_BREAKPOINT = 860.dp

/**
 * The per-module dependency manager, **embedded in a module's detail screen** (the host owns the module
 * header / back / tab chrome). A toolbar (Declared/Resolved tabs, a Tree/Graph sub-toggle on Resolved ·
 * Repositories · Add); a live **download/resolution panel** while resolving; an Add flow (centered dialog on desktop,
 * bottom sheet on phone) that adds a **library/AAR**, imports a **BOM platform**, or depends on **another
 * module**; a **Repositories** manager for custom Maven repos; a remove confirmation; and toasts. Talks
 * only to [IdeBackend].
 */
@Composable
fun DependenciesPane(
    backend: IdeBackend,
    moduleName: String,
    codeFont: FontFamily = FontFamily.Monospace,
    fileActions: FileActions = FileActions.None,
    modifier: Modifier = Modifier,
) {
    val state = rememberDependenciesPaneState(backend, moduleName)
    val resolveState by backend.deps.depsState.collectAsState()
    val resolving = state.loading || resolveState.resolving

    BoxWithConstraints(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val expanded = maxWidth >= DEPS_EXPANDED_BREAKPOINT
        Column(Modifier.fillMaxSize()) {
            DepPaneToolbar(
                state.tab, state::selectTab, state.resolvedView, state::selectResolvedView,
                state::openAdd, state::openRepositories, state::retryResolution,
                resolving, resolveState.message, compact = !expanded,
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
            DepBody(
                state.deps, state.loading, state.tab, state.resolvedView, resolveState, codeFont,
                Modifier.weight(1f).fillMaxWidth(), state::askRemove, state::startEdit,
                state::excludeTransitive, state::removeExclusion,
            )
        }

        // ---- Add flow + Repositories: centered dialogs on desktop, bottom sheets on phone ----
        if (expanded) {
            DropdownOverlay(visible = state.addOpen, onDismiss = state::closeAdd, topPadding = 64.dp) {
                OverlayCard(maxWidth = 640.dp) {
                    AddDependencyContent(state, codeFont, fileActions, Modifier.padding(20.dp).fillMaxWidth())
                }
            }
            DropdownOverlay(visible = state.reposOpen, onDismiss = state::closeRepositories, topPadding = 64.dp) {
                OverlayCard(maxWidth = 560.dp) {
                    RepositoriesContent(backend, codeFont, Modifier.padding(20.dp).fillMaxWidth())
                }
            }
        } else {
            // Opens near-full (the content is dense) and the sheet still drags up to true full screen; the
            // content fills the sheet (weight + fillHeight) so the results list uses the room, not empty space.
            BottomSheet(visible = state.addOpen, onDismiss = state::closeAdd, heightFraction = 0.94f) {
                AddDependencyContent(state, codeFont, fileActions, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp, vertical = 4.dp), fillHeight = true)
            }
            BottomSheet(visible = state.reposOpen, onDismiss = state::closeRepositories, heightFraction = 0.7f) {
                RepositoriesContent(backend, codeFont, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp, vertical = 4.dp), fillHeight = true)
            }
        }

        // ---- remove confirmation ----
        ConfirmRemoveDialog(
            coordinate = state.pendingRemove,
            moduleName = moduleName,
            onDismiss = state::cancelRemove,
            onConfirm = state::confirmRemove,
        )

        // ---- edit dependency (version, scope, exclusions) ----
        state.pendingEdit?.let { node ->
            EditDependencySheet(
                backend = backend,
                moduleName = moduleName,
                androidModule = state.deps?.acceptsAar == true,
                node = node,
                codeFont = codeFont,
                expanded = expanded,
                onDismiss = state::cancelEdit,
                onSave = { version, configuration, exclusions ->
                    state.saveEdit(node, version, configuration, exclusions)
                },
                onApplyConfiguration = if (node.local) ({ picked -> state.applyLocalConfiguration(node, picked) }) else null,
                onRemove = { state.removeFromEdit(node) },
            )
        }

        // ---- toast ----
        ToastHost(state.toast, Modifier.align(Alignment.BottomCenter), onAction = state::takeToastAction)
    }
}

@Composable
private fun OverlayCard(maxWidth: androidx.compose.ui.unit.Dp, content: @Composable () -> Unit) {
    Column(
        Modifier.padding(horizontal = 12.dp).widthIn(max = maxWidth).fillMaxWidth()
            .background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.xl))
            .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.xl)),
    ) { content() }
}

// ---- toolbar ------------------------------------------------------------------------------------

@Composable
private fun DepPaneToolbar(
    tab: DepTab,
    onTab: (DepTab) -> Unit,
    resolvedView: DepView,
    onView: (DepView) -> Unit,
    onAdd: () -> Unit,
    onRepos: () -> Unit,
    onResolve: () -> Unit,
    resolving: Boolean,
    resolveMessage: String,
    compact: Boolean,
) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TabToggle(tab, onTab, compact = compact)
        if (tab == DepTab.Resolved) ViewToggle(resolvedView, onView, compact = true)
        if (resolving) {
            CircularProgressIndicator(Modifier.size(16.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
            if (!compact) Text(resolveMessage.ifBlank { stringResource(Res.string.dep_resolving) }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
        Spacer(Modifier.weight(1f))
        // Force a fresh resolve of the declared deps — clears the reconcile marker so resolver changes
        // (e.g. new variant/constraint handling) actually re-apply to a project whose deps are unchanged.
        IconButtonCa(CaIcons.refresh, stringResource(Res.string.dep_re_resolve), onClick = { if (!resolving) onResolve() })
        // Labelled where there is room: it is a rare action, and an icon alone does not say "where libraries
        // come from".
        if (compact) IconButtonCa(CaIcons.repository, stringResource(Res.string.dep_repositories), onClick = onRepos)
        else RepositoriesButton(onRepos)
        PrimaryButton(stringResource(Res.string.add), onClick = onAdd, icon = CaIcons.plus, iconOnly = compact)
    }
}

// ---- repositories manager -----------------------------------------------------------------------

/** The toolbar's way into the Repositories manager on a wide pane: the icon with its name beside it. */
@Composable
private fun RepositoriesButton(onClick: () -> Unit) {
    Row(
        Modifier.height(38.dp).clip(MaterialTheme.shapes.small).clickable(onClick = onClick).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(CaIcons.repository, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(Res.string.dep_repositories), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
    }
}

// ---- body: loading panel / content --------------------------------------------------------------

@Composable
private fun DepBody(
    deps: UiModuleDeps?,
    loading: Boolean,
    tab: DepTab,
    resolvedView: DepView,
    resolveState: DepsResolveState,
    codeFont: FontFamily,
    modifier: Modifier,
    onRemove: (String) -> Unit,
    onEdit: (UiDependencyNode) -> Unit,
    onExcludeTransitive: (root: UiDependencyNode, transitive: UiDependencyNode) -> Unit,
    onRemoveExclusion: (root: UiDependencyNode, exclusion: String) -> Unit,
) {
    Crossfade(targetState = loading, animationSpec = tween(Motion.BASE), label = "depBody", modifier = modifier) { isLoading ->
        when {
            isLoading -> ResolvingPanel(resolveState)
            deps == null -> Empty(stringResource(Res.string.dep_load_failed))
            // The persistent error state carries the (heuristic) why per coordinate, surfaced here too, and
            // alongside it the declarations that resolved to nothing at all.
            else -> DepContent(
                deps, tab, resolvedView, codeFont,
                resolveState.unresolved.associate { it.coordinate to it.reason },
                resolveState.warnings.associate { it.coordinate to it.message },
                onRemove, onEdit, onExcludeTransitive, onRemoveExclusion,
            )
        }
    }
}

/** The download/resolution experience: a centered card with a spinner, the live step message, and a bar. */
@Composable
private fun ResolvingPanel(state: DepsResolveState) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(24.dp)
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(Ca.radius.lg))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.lg))
                .padding(24.dp)
                .entranceSlideUp(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(Modifier.size(30.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp)
            Text(stringResource(Res.string.dep_resolving_dependencies), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(state.message.ifBlank { stringResource(Res.string.dep_downloading_artifacts) }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            ResolveBar(state.fraction)
        }
    }
}

/** Determinate when [fraction] is in 0..1, otherwise an indeterminate sweep — the spec's progress recipe. */
@Composable
internal fun ResolveBar(fraction: Double) {
    if (fraction in 0.0..1.0) {
        LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth().height(4.dp),
            color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    }
}

@Composable
private fun DepContent(deps: UiModuleDeps, tab: DepTab, resolvedView: DepView, codeFont: FontFamily, reasons: Map<String, String>, emptyReasons: Map<String, String>, onRemove: (String) -> Unit, onEdit: (UiDependencyNode) -> Unit, onExcludeTransitive: (root: UiDependencyNode, transitive: UiDependencyNode) -> Unit, onRemoveExclusion: (root: UiDependencyNode, exclusion: String) -> Unit) {
    val nodesByCoord = remember(deps) { deps.nodes.associateBy { it.coordinate } }
    val expanded = remember(deps) { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val unresolvedSet = remember(deps) { deps.unresolved.toSet() }
    // Only a major-version clash (semver-incompatible) is flagged on a row; benign newest-wins differences
    // are counted in the summary, not painted on every node. Keyed by `group:name`.
    val realConflicts = remember(deps) { deps.conflicts.filter(::isRealConflict).associateBy { it.artifact } }
    fun conflictFor(node: UiDependencyNode): UiVersionConflict? = realConflicts["${node.group}:${node.name}"]

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) { distinctKeys {
        // A quiet, collapsible conflict summary: real (major-version) clashes are listed for review; benign
        // newest-wins differences are just counted (the per-row warning glyph flags the real ones in place).
        if (deps.conflicts.isNotEmpty()) item("conflicts") {
            ConflictSummaryBanner(deps.conflicts, realConflicts.keys, codeFont, Modifier.animateItem())
        }
        if (deps.cycles.isNotEmpty()) item("cycles") {
            BannerCard(CaIcons.refresh, MaterialTheme.colorScheme.error, pluralStringResource(Res.plurals.dep_cycles, deps.cycles.size, deps.cycles.size), Modifier.animateItem()) {
                deps.cycles.forEach { cycle -> Text(cycle.joinToString(" → ") { it.substringBeforeLast(':') }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont)) }
            }
        }
        if (deps.unresolved.isNotEmpty()) item("unresolved") {
            BannerCard(CaIcons.error, MaterialTheme.colorScheme.error, stringResource(Res.string.dep_unresolved_count, deps.unresolved.size), Modifier.animateItem()) {
                deps.unresolved.forEach { coord ->
                    Text(coord, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont))
                    reasons[coord]?.let { Text(it, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
        // Declarations that resolved cleanly and contributed nothing: no artifact of their own, no
        // transitives. A caution rather than an error, since nothing failed and there is nothing to retry.
        if (emptyReasons.isNotEmpty()) item("resolved-empty") {
            BannerCard(CaIcons.warning, Ide.colors.warning, stringResource(Res.string.dep_empty_count, emptyReasons.size), Modifier.animateItem()) {
                emptyReasons.forEach { (coord, why) ->
                    Text(coord, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont))
                    Text(why, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        when (tab) {
            // What the module declares: the roots you added, each showing its resolved version + scope, or a
            // red "unresolved" badge when resolution couldn't satisfy it. Expand a row to peek at its
            // (resolved) transitive children.
            DepTab.Declared -> {
                if (deps.declared.isEmpty()) item("empty") { EmptyRow(stringResource(Res.string.dep_none_declared)) }
                // A module may declare the same coordinate more than once (two scopes, or one per variant),
                // so the coordinate alone is not unique and a lazy list rejects a repeated key. The
                // declaration index disambiguates, and declaration order is stable.
                itemsIndexedKeyed(deps.declared, key = { i, node -> "decl:$i:${node.coordinate}" }) { i, node ->
                    val rowKey = "decl:$i:${node.coordinate}"
                    val open = expanded[rowKey] == true
                    Column(Modifier.fillMaxWidth().animateItem()) {
                        DependencyRow(node, codeFont, depth = 0, expandable = node.children.isNotEmpty(), expanded = open,
                            onToggle = { expanded[rowKey] = !open },
                            onRemove = { onRemove(node.coordinate) }, unresolved = node.coordinate in unresolvedSet,
                            conflict = conflictFor(node),
                            // A local jar/aar edits too, though only its configuration (it has no version or graph).
                            onEdit = if (node.kind == UiDepKind.Jar || node.kind == UiDepKind.Aar) ({ onEdit(node) }) else null)
                        AnimatedVisibility(open, enter = expandVertically(tween(Motion.FAST)) + fadeIn(), exit = shrinkVertically(tween(Motion.FAST)) + fadeOut()) {
                            Column {
                                // The transitive's overflow menu excludes it from this (declared) root.
                                val onExclude: ((UiDependencyNode) -> Unit)? = if (node.excludable()) ({ t -> onExcludeTransitive(node, t) }) else null
                                node.children.forEach { childCoord -> nodesByCoord[childCoord]?.let { TransitiveRow(it, codeFont, depth = 1, onExclude = onExclude) } }
                                // Excluded entries (group:name) shown as their own rows with an "excluded" pill,
                                // each re-includable via its overflow menu.
                                node.exclusions.forEach { excl -> ExcludedRow(excl, codeFont) { onRemoveExclusion(node, excl) } }
                            }
                        }
                    }
                }
            }
            // The resolved transitive closure (declared + everything pulled in), as a tree rooted at the
            // declared deps or a flat listing.
            DepTab.Resolved -> when (resolvedView) {
                DepView.Tree -> {
                    if (deps.declared.isEmpty()) item("empty") { EmptyRow(stringResource(Res.string.dep_nothing_resolved)) }
                    // Seed each root's key path with its declaration index, so two declarations of one
                    // coordinate produce distinct row keys instead of a duplicate the lazy list rejects.
                    deps.declared.forEachIndexed { i, root ->
                        treeRows(root, root, nodesByCoord, 0, listOf("#$i"), expanded, codeFont, realConflicts, { onRemove(root.coordinate) }, onExcludeTransitive)
                    }
                }
                DepView.Graph -> {
                    if (deps.nodes.isEmpty()) item("empty") { EmptyRow(stringResource(Res.string.dep_nothing_resolved)) }
                    // Collapse to one row per coordinate before keying by it — the backend's resolved list can
                    // carry a coordinate twice (e.g. merged across configurations/variants), and a duplicate
                    // lazy key throws in the measure pass. Matches the by-coordinate `nodesByCoord` map above.
                    val sorted = deps.nodes.distinctBy { it.coordinate }
                        .sortedWith(compareByDescending<UiDependencyNode> { it.declared }.thenBy { it.coordinate })
                    itemsKeyed(sorted, key = { "graph:${it.coordinate}" }) { node -> Box(Modifier.animateItem()) { GraphRow(node, nodesByCoord, codeFont, conflictFor(node)) } }
                }
            }
        }
    } }
}

@Composable
private fun ToastHost(toast: ToastMsg?, modifier: Modifier, onAction: () -> Unit = {}) {
    Box(modifier.fillMaxWidth().padding(bottom = 28.dp), contentAlignment = Alignment.Center) {
        AnimatedVisibility(
            visible = toast != null,
            enter = slideInVertically(tween(Motion.BASE, easing = Motion.spring)) { it } + fadeIn(tween(Motion.BASE)),
            exit = slideOutVertically(tween(Motion.FAST)) { it } + fadeOut(tween(Motion.FAST)),
        ) {
            val t = toast
            Row(
                Modifier.background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.pill))
                    .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.pill)).padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(if (t?.error == true) CaIcons.warning else CaIcons.check, null, Modifier.size(16.dp), tint = if (t?.error == true) MaterialTheme.colorScheme.error else Ide.colors.run)
                Text(t?.text ?: "", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                t?.actionLabel?.let { label ->
                    TextButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp), modifier = Modifier.height(32.dp)) {
                        Text(label, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

// ---- small shared pieces ------------------------------------------------------------------------

@Composable
private fun ViewToggle(view: DepView, onSelect: (DepView) -> Unit, compact: Boolean = false) {
    Row(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.sm)).padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        DepView.entries.forEach { v -> SegItem(v.icon, v.label(), v == view, compact) { onSelect(v) } }
    }
}

@Composable
private fun TabToggle(tab: DepTab, onSelect: (DepTab) -> Unit, compact: Boolean = false) {
    Row(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.sm)).padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        DepTab.entries.forEach { t -> SegItem(t.icon, t.label(), t == tab, compact) { onSelect(t) } }
    }
}

@Composable
private fun SegItem(icon: ImageVector, label: String, active: Boolean, compact: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent, tween(Motion.FAST), label = "segBg")
    Row(
        Modifier.background(bg, RoundedCornerShape(Ca.radius.xs)).clickable(remember { MutableInteractionSource() }, null, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, label, Modifier.size(14.dp), tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        if (!compact) Text(label, color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}
