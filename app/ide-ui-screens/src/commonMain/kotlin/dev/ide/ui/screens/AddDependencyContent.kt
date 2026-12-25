package dev.ide.ui.screens

import dev.ide.ui.distinctKeys
import dev.ide.ui.itemsKeyed
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiArtifactHit
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Motion
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.dep_mode_library
import dev.ide.ui.generated.resources.dep_mode_platform
import dev.ide.ui.generated.resources.add
import dev.ide.ui.generated.resources.dep_add_dependency
import dev.ide.ui.generated.resources.dep_add_exact
import dev.ide.ui.generated.resources.dep_add_infer_group
import dev.ide.ui.generated.resources.dep_add_named
import dev.ide.ui.generated.resources.dep_add_versionless
import dev.ide.ui.generated.resources.dep_adding
import dev.ide.ui.generated.resources.dep_all_variants
import dev.ide.ui.generated.resources.dep_already_in_project
import dev.ide.ui.generated.resources.dep_attach_named
import dev.ide.ui.generated.resources.dep_back_to_search
import dev.ide.ui.generated.resources.dep_bom_badge
import dev.ide.ui.generated.resources.dep_choose_local_file
import dev.ide.ui.generated.resources.dep_copied_into_libs
import dev.ide.ui.generated.resources.dep_firebase_subtitle
import dev.ide.ui.generated.resources.dep_import_as_platform
import dev.ide.ui.generated.resources.dep_incompatible
import dev.ide.ui.generated.resources.dep_location_subtitle
import dev.ide.ui.generated.resources.dep_maps_subtitle
import dev.ide.ui.generated.resources.dep_mode_local
import dev.ide.ui.generated.resources.dep_mode_module
import dev.ide.ui.generated.resources.dep_no_local_libs
import dev.ide.ui.generated.resources.dep_no_other_modules
import dev.ide.ui.generated.resources.dep_index_unreachable
import dev.ide.ui.generated.resources.dep_no_results
import dev.ide.ui.generated.resources.dep_options_summary
import dev.ide.ui.generated.resources.dep_other_sources
import dev.ide.ui.generated.resources.dep_play_auth_subtitle
import dev.ide.ui.generated.resources.dep_quick_start
import dev.ide.ui.generated.resources.dep_resolving_transitive
import dev.ide.ui.generated.resources.dep_scope
import dev.ide.ui.generated.resources.dep_search_hint
import dev.ide.ui.generated.resources.dep_show_options
import dev.ide.ui.generated.resources.dep_source_local
import dev.ide.ui.generated.resources.dep_source_module
import dev.ide.ui.generated.resources.dep_type_to_search
import dev.ide.ui.generated.resources.dep_variant
import org.jetbrains.compose.resources.stringResource

// Adding a dependency: search, an exact coordinate, another module or a local jar/aar.

// ---- Add dependency (shared by the desktop dialog + phone sheet) --------------------------------

@Composable
internal fun AddDependencyContent(
    pane: DependenciesPaneState,
    codeFont: FontFamily,
    fileActions: FileActions,
    modifier: Modifier = Modifier,
    // True in the (mobile) bottom sheet: the results area fills the sheet height instead of capping at 360dp,
    // so a near-/full-screen sheet shows more results rather than empty space. False in the desktop dialog.
    fillHeight: Boolean = false,
) {
    val state = rememberAddDependencyState(pane, fileActions)
    val backend = pane.backend
    val moduleName = pane.moduleName
    val resolveState by backend.deps.depsState.collectAsState()

    // Module / local-file are SOURCES, not search modes: picking one takes over the body and the search
    // field steps aside, with the title row carrying the way back. Everything else is one search.
    val picking = state.mode == AddMode.Module || state.mode == AddMode.Local

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (picking) IconButtonCa(
                CaIcons.arrowLeft, stringResource(Res.string.dep_back_to_search),
                onClick = { state.selectMode(AddMode.Library) }, boxSize = 32, iconSize = 18,
            )
            Text(
                if (picking) state.mode.label() else stringResource(Res.string.dep_add_dependency),
                color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
            )
        }

        // The only chrome above the results. There is no BOM mode to pick any more: a platform is recognised
        // from its POM-only packaging on the row that offers it, so one query covers libraries and BOMs both.
        if (!picking) OutlinedTextField(
            value = state.query,
            onValueChange = state::updateQuery,
            enabled = !state.busy,
            singleLine = true,
            placeholder = {
                Text(stringResource(Res.string.dep_search_hint), maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            leadingIcon = { Icon(CaIcons.search, null, Modifier.size(18.dp)) },
            trailingIcon = {
                if (state.searching) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            },
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
            shape = RoundedCornerShape(Ca.radius.control),
            modifier = Modifier.fillMaxWidth(),
        )

        if (!state.busy) AddOptions(state)

        state.error?.let { msg ->
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(MaterialTheme.colorScheme.error.copy(alpha = 0.10f), RoundedCornerShape(Ca.radius.sm)).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(CaIcons.warning, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.error)
                Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }

        // The results area: fills the sheet height on mobile (fillHeight), or caps at 360dp in the dialog.
        val listModifier = if (fillHeight) Modifier.fillMaxWidth().fillMaxHeight() else Modifier.fillMaxWidth().heightIn(max = 360.dp)

        // While adding: a live download panel. Otherwise: the results / picker for the chosen source.
        Crossfade(targetState = state.busy, animationSpec = tween(Motion.BASE), label = "addBody",
            modifier = if (fillHeight) Modifier.weight(1f) else Modifier) { isBusy ->
            if (isBusy) {
                Column(Modifier.fillMaxWidth().heightIn(min = 160.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Spacer(Modifier.height(20.dp))
                    CircularProgressIndicator(Modifier.size(28.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp)
                    Text(stringResource(Res.string.dep_adding, state.adding?.let(::shortCoord) ?: ""), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    Text(resolveState.message.ifBlank { stringResource(Res.string.dep_resolving_transitive) }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    ResolveBar(resolveState.fraction)
                }
            } else if (state.mode == AddMode.Module) {
                LazyColumn(listModifier) {
                    if (state.moduleTargets.isEmpty()) item { EmptyRow(stringResource(Res.string.dep_no_other_modules)) }
                    itemsKeyed(state.moduleTargets, key = { it }) { target ->
                        ModuleTargetRow(target, Modifier.animateItem()) { state.add(target) }
                    }
                }
            } else if (state.mode == AddMode.Local) {
                LocalLibraryBody(
                    candidates = state.localCandidates,
                    canPick = state.canPickLocalFile,
                    codeFont = codeFont,
                    onPick = state::pickLocalFile,
                    onAttach = { path -> state.add(path) },
                )
            } else if (state.query.isBlank()) {
                AddEmptyState(state, backend, moduleName, listModifier)
            } else {
                val typed = sanitizeCoordinateInput(state.query)
                LazyColumn(listModifier) { distinctKeys {
                    // Direct add of a typed coordinate — the only way to add a versionless `group:name`
                    // (resolved against the module's imported platforms) or a coordinate not in the index.
                    if (looksLikeCoordinate(typed)) item("direct:$typed") {
                        DirectAddRow(typed, codeFont, Modifier.animateItem()) { asPlatform -> state.add(typed, asPlatform) }
                    }
                    itemsKeyed(state.results, key = { it.coordinate }) { hit ->
                        AddResultRow(hit, codeFont, Modifier.animateItem()) { state.add(hit.coordinate, hit.isBom) }
                    }
                    if (typed.length >= 2 && state.results.isEmpty() && !state.searching && !looksLikeCoordinate(typed)) item {
                        // "Nothing matched" and "nothing answered" ask different things of the user, and
                        // only one of them is something the app actually found out.
                        EmptyRow(
                            stringResource(
                                if (state.indexUnavailable) Res.string.dep_index_unreachable
                                else Res.string.dep_no_results,
                            ),
                        )
                    }
                    if (typed.length < 2) item { EmptyRow(stringResource(Res.string.dep_type_to_search)) }
                } }
            }
        }
    }
}

/** A BOM is published POM-only; that is what distinguishes it from a library on a search hit. */
private val UiArtifactHit.isBom: Boolean get() = packaging.equals("pom", ignoreCase = true)

/** Whether a typed coordinate names a BOM, by the Maven convention of a `-bom` artifact suffix. */
private fun coordinateIsBom(coordinate: String): Boolean =
    coordinate.split(":").getOrNull(1)?.let { it == "bom" || it.endsWith("-bom") } == true

/**
 * Scope + variant as ONE line that reads as a sentence ("implementation · All variants") and opens on tap.
 * Both were permanently-visible horizontally-scrolling chip rows, which cost two rows of the sheet on every
 * add while almost every add takes the defaults.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddOptions(state: AddDependencyState) {
    val allVariants = stringResource(Res.string.dep_all_variants)
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(Ca.radius.sm))
                .clickable(remember { MutableInteractionSource() }, null, onClick = state::toggleOptions)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                stringResource(Res.string.dep_options_summary, state.configuration, state.variant ?: allVariants),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Icon(
                if (state.optionsOpen) CaIcons.chevronUp else CaIcons.chevronDown,
                stringResource(Res.string.dep_show_options), Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
        }
        AnimatedVisibility(state.optionsOpen, enter = expandVertically(tween(Motion.FAST)) + fadeIn(), exit = shrinkVertically(tween(Motion.FAST)) + fadeOut()) {
            Column(Modifier.padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // FlowRow, not a horizontal scroller: every option stays reachable without a hidden swipe.
                OptionLabel(stringResource(Res.string.dep_scope))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    depConfigurations(state.androidModule, state.configuration).forEach { s ->
                        OptionChip(s, s == state.configuration) { state.selectConfiguration(s) }
                    }
                }
                if (state.variants.isNotEmpty()) {
                    OptionLabel(stringResource(Res.string.dep_variant))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OptionChip(allVariants, state.variant == null) { state.selectVariant(null) }
                        state.variants.forEach { v -> OptionChip(v, v == state.variant) { state.selectVariant(v) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddMode.label(): String = when (this) {
    AddMode.Library -> stringResource(Res.string.dep_mode_library)
    AddMode.Platform -> stringResource(Res.string.dep_mode_platform)
    AddMode.Module -> stringResource(Res.string.dep_mode_module)
    AddMode.Local -> stringResource(Res.string.dep_mode_local)
}

@Composable
private fun OptionLabel(text: String) {
    Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun OptionChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1) },
        shape = RoundedCornerShape(Ca.radius.pill),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    )
}

/**
 * What an empty query offers instead of a blank list: the one-tap Google libraries that used to sit in a
 * permanent "suggested" chip row, and the two non-search sources (another module, a local file) that used to
 * be modes you had to choose BEFORE you could type anything.
 */
@Composable
private fun AddEmptyState(
    state: AddDependencyState,
    backend: IdeBackend,
    moduleName: String,
    modifier: Modifier,
) {
    LazyColumn(modifier) { distinctKeys {
        item("quick-header") { SectionLabel(stringResource(Res.string.dep_quick_start)) }
        item("firebase") {
            AddSourceRow("F", Ide.colors.warning, "Firebase", stringResource(Res.string.dep_firebase_subtitle)) {
                state.quickAdd("Firebase") { backend.deps.addFirebase(moduleName) }
            }
        }
        item("play-auth") {
            AddSourceRow("G", Ide.colors.info, "Play Services Auth", stringResource(Res.string.dep_play_auth_subtitle)) {
                state.quickAdd("Play Services Auth") { backend.deps.addGooglePlayServices(moduleName, listOf("com.google.android.gms:play-services-auth:21.2.0")) }
            }
        }
        item("maps") {
            AddSourceRow("G", Ide.colors.info, "Maps", stringResource(Res.string.dep_maps_subtitle)) {
                state.quickAdd("Maps") { backend.deps.addGooglePlayServices(moduleName, listOf("com.google.android.gms:play-services-maps:19.0.0")) }
            }
        }
        item("location") {
            AddSourceRow("G", Ide.colors.info, "Location", stringResource(Res.string.dep_location_subtitle)) {
                state.quickAdd("Location") { backend.deps.addGooglePlayServices(moduleName, listOf("com.google.android.gms:play-services-location:21.3.0")) }
            }
        }
        item("sources-header") {
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            SectionLabel(stringResource(Res.string.dep_other_sources))
        }
        item("module") {
            AddSourceRow("M", MaterialTheme.colorScheme.primary, stringResource(Res.string.dep_mode_module), stringResource(Res.string.dep_source_module)) {
                state.selectMode(AddMode.Module)
            }
        }
        item("local") {
            AddSourceRow("L", Ide.colors.run, stringResource(Res.string.dep_mode_local), stringResource(Res.string.dep_source_local)) {
                state.selectMode(AddMode.Local)
            }
        }
    } }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
    )
}

/** A one-tap entry in the empty state — a quick-add library or a non-search source. */
@Composable
private fun AddSourceRow(letter: String, color: Color, title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(Ca.radius.sm))
            .clickable(remember { MutableInteractionSource() }, null, onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(letter, color)
        Column(Modifier.weight(1f)) {
            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(CaIcons.chevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.outline)
    }
}

/** A pickable module to depend on (Module mode). */
@Composable
private fun ModuleTargetRow(name: String, modifier: Modifier, onAdd: () -> Unit) {
    Row(
        modifier.fillMaxWidth().height(48.dp).clickable(remember { MutableInteractionSource() }, null, onClick = onAdd).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox("M", MaterialTheme.colorScheme.primary)
        Text(":$name", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_add_named, name), onClick = onAdd, active = true, boxSize = 32, iconSize = 18)
    }
}

/** A row offering to add the literally-typed coordinate (handles versionless `group:name` + BOMs). */
@Composable
private fun DirectAddRow(coordinate: String, codeFont: FontFamily, modifier: Modifier, onAdd: (asPlatform: Boolean) -> Unit) {
    val (group, name, version) = splitCoordinate(coordinate)
    val parts = coordinate.split(":")
    // `name:version` (2nd segment version-like) is a full add whose group is inferred by search; only a
    // `group:name` whose 2nd segment is NOT a version is truly versionless (a BOM supplies the version).
    val secondIsVersion = parts.getOrNull(1)?.firstOrNull()?.isDigit() == true
    val versionless = parts.size == 2 && !secondIsVersion
    val inferGroup = parts.size == 2 && secondIsVersion
    // No Platform mode to select any more: a typed `…:…-bom:…` imports itself as a platform.
    val isBom = coordinateIsBom(coordinate)
    val color = if (isBom) Ide.colors.info else MaterialTheme.colorScheme.primary
    val explainer = when {
        isBom -> stringResource(Res.string.dep_import_as_platform)
        versionless -> stringResource(Res.string.dep_add_versionless)
        inferGroup -> stringResource(Res.string.dep_add_infer_group)
        else -> stringResource(Res.string.dep_add_exact)
    }
    Row(
        modifier.fillMaxWidth().height(52.dp).clickable(remember { MutableInteractionSource() }, null) { onAdd(isBom) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(if (isBom) "B" else "+", color)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (version.isNotEmpty()) VersionTag(version, codeFont)
            }
            // The group leads the subtitle when it's known, so the row still says WHICH artifact this is;
            // the explainer follows because a typed coordinate can mean several different adds.
            Text(
                if (group.isNotEmpty()) "$group · $explainer" else explainer,
                color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_add_named, coordinate), onClick = { onAdd(isBom) }, active = true, boxSize = 32, iconSize = 18)
    }
}

/**
 * The Local-file add mode: pick a `.jar`/`.aar` from the device (copied into the module's `libs/`), or
 * attach one already in the project tree (e.g. imported earlier). AAR compatibility is enforced by the
 * backend; rejected picks surface as the inline error.
 */
@Composable
private fun LocalLibraryBody(
    candidates: List<String>,
    canPick: Boolean,
    codeFont: FontFamily,
    onPick: () -> Unit,
    onAttach: (String) -> Unit,
) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) { distinctKeys {
        if (canPick) item("pick") {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(Ca.radius.md))
                    .clickable(remember { MutableInteractionSource() }, null, onClick = onPick)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(CaIcons.plus, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(Res.string.dep_choose_local_file), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(Res.string.dep_copied_into_libs), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (candidates.isNotEmpty()) {
            item("from-project") {
                Text(stringResource(Res.string.dep_already_in_project), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            }
            itemsKeyed(candidates, key = { "local:$it" }) { path ->
                LocalCandidateRow(path, codeFont, Modifier.animateItem()) { onAttach(path) }
            }
        }
        if (!canPick && candidates.isEmpty()) item("empty") {
            EmptyRow(stringResource(Res.string.dep_no_local_libs))
        }
    } }
}

/** A `.jar`/`.aar` file already in the project tree, offered for one-tap attach as a local library. */
@Composable
private fun LocalCandidateRow(path: String, codeFont: FontFamily, modifier: Modifier, onAttach: () -> Unit) {
    val fileName = path.substringAfterLast('/').substringAfterLast('\\')
    val isAar = fileName.endsWith(".aar", ignoreCase = true)
    Row(
        modifier.fillMaxWidth().height(52.dp).clickable(remember { MutableInteractionSource() }, null, onClick = onAttach).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(if (isAar) "A" else "J", if (isAar) Ide.colors.run else Ide.colors.warning)
        Column(Modifier.weight(1f)) {
            Text(fileName, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(path, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall.copy(fontFamily = codeFont), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_attach_named, fileName), onClick = onAttach, active = true, boxSize = 32, iconSize = 18)
    }
}

@Composable
private fun AddResultRow(hit: UiArtifactHit, codeFont: FontFamily, modifier: Modifier, onAdd: () -> Unit) {
    val isAar = hit.packaging.equals("aar", ignoreCase = true)
    val (group, name, version) = splitCoordinate(hit.coordinate)
    val letter = when {
        hit.isBom -> "B"
        isAar -> "A"
        else -> "J"
    }
    val letterColor = when {
        !hit.compatible -> MaterialTheme.colorScheme.error
        hit.isBom -> Ide.colors.info
        isAar -> Ide.colors.run
        else -> Ide.colors.warning
    }
    Row(
        modifier.fillMaxWidth().height(52.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(letter, letterColor)
        // Two lines, matching the declared list: the artifact NAME (the part you actually recognise) and its
        // version read first, with the group demoted to the subtitle. A single `group:name:version` line put
        // the least distinctive part first and ellipsized away the version on any real coordinate.
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    name,
                    color = if (hit.compatible) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
                    fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (version.isNotEmpty()) VersionTag(version, codeFont)
                // Says what the row will DO, now that there is no BOM mode to have chosen beforehand.
                if (hit.isBom) Box(
                    Modifier.background(Ide.colors.info.copy(alpha = 0.16f), RoundedCornerShape(Ca.radius.pill)).padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(stringResource(Res.string.dep_bom_badge), color = Ide.colors.info, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
            // Line 2 is the GROUP on every row — including a BOM, whose badge already says what it is, so
            // the subtitle is free to carry the part that tells two same-named artifacts apart. Only a
            // rejected hit displaces it, because why it can't be added matters more than where it lives.
            val reason = hit.incompatibleReason?.takeIf { !hit.compatible }
            val subtitle = reason ?: group.ifEmpty { hit.packaging }
            Text(
                subtitle,
                color = if (reason != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = if (reason == null && group.isNotEmpty()) codeFont else FontFamily.Default),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (hit.compatible) IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_add_named, hit.coordinate), onClick = onAdd, active = true, boxSize = 32, iconSize = 18)
        else Icon(CaIcons.warning, stringResource(Res.string.dep_incompatible), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
    }
}

/**
 * Split a typed or searched coordinate into (group, name, version). A search hit is always
 * `group:name:version`; a TYPED one may be `group:name` (versionless, a platform supplies the version) or
 * `name:version` (the group is inferred by search) — told apart by whether the 2nd segment looks like a
 * version. An unknown part comes back empty.
 */
private fun splitCoordinate(coordinate: String): Triple<String, String, String> {
    val parts = coordinate.split(":")
    return when {
        parts.size >= 3 -> Triple(parts[0], parts[1], parts[2])
        parts.size == 2 && parts[1].firstOrNull()?.isDigit() == true -> Triple("", parts[0], parts[1])
        parts.size == 2 -> Triple(parts[0], parts[1], "")
        else -> Triple("", coordinate, "")
    }
}
