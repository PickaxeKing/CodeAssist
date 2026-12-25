package dev.ide.ui.screens

import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.Button
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiCachedVersion
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.components.DropdownOverlay
import dev.ide.ui.components.CaDropdownMenu
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.cancel
import dev.ide.ui.generated.resources.close
import dev.ide.ui.generated.resources.dep_configuration
import dev.ide.ui.generated.resources.dep_config_more
import dev.ide.ui.generated.resources.dep_config_desc_implementation
import dev.ide.ui.generated.resources.dep_config_desc_api
import dev.ide.ui.generated.resources.dep_config_desc_compile_only
import dev.ide.ui.generated.resources.dep_config_desc_runtime_only
import dev.ide.ui.generated.resources.dep_config_desc_test
import dev.ide.ui.generated.resources.dep_config_desc_natives
import dev.ide.ui.generated.resources.dep_config_desc_desugaring
import dev.ide.ui.generated.resources.dep_remove_from_module
import dev.ide.ui.generated.resources.dep_delete_version_named
import dev.ide.ui.generated.resources.dep_downloaded_empty
import dev.ide.ui.generated.resources.dep_downloaded_help
import dev.ide.ui.generated.resources.dep_edit_dependency
import dev.ide.ui.generated.resources.dep_exclusions_help
import dev.ide.ui.generated.resources.dep_exclusions_hint
import dev.ide.ui.generated.resources.dep_in_use
import dev.ide.ui.generated.resources.dep_loading_versions
import dev.ide.ui.generated.resources.dep_remove_confirm
import dev.ide.ui.generated.resources.dep_remove_dependency
import dev.ide.ui.generated.resources.dep_section_downloaded
import dev.ide.ui.generated.resources.dep_section_exclusions
import dev.ide.ui.generated.resources.dep_section_version
import dev.ide.ui.generated.resources.dep_selected
import dev.ide.ui.generated.resources.dep_version_hint
import dev.ide.ui.generated.resources.dep_versions_load_failed
import dev.ide.ui.generated.resources.remove
import dev.ide.ui.generated.resources.save
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt
import dev.ide.ui.theme.eyebrow

// Editing or removing one declared dependency: version, configuration, exclusions and the downloaded copies.

// ---- confirm dialog + toast ---------------------------------------------------------------------

@Composable
internal fun ConfirmRemoveDialog(coordinate: String?, moduleName: String?, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    // Retain the last coordinate so the exit animation doesn't flash empty.
    var shown by remember { mutableStateOf<String?>(null) }
    if (coordinate != null) shown = coordinate
    DropdownOverlay(visible = coordinate != null, onDismiss = onDismiss, topPadding = 140.dp) {
        Column(
            Modifier.padding(horizontal = 12.dp).widthIn(max = 460.dp).fillMaxWidth()
                .background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.xl))
                .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.xl)).padding(20.dp),
        ) {
            Text(stringResource(Res.string.dep_remove_dependency), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(stringResource(Res.string.dep_remove_confirm, shown?.let(::shortCoord) ?: "", moduleName ?: ""),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Spacer(Modifier.weight(1f))
                DialogButton(stringResource(Res.string.cancel), destructive = false, onClick = onDismiss)
                DialogButton(stringResource(Res.string.remove), destructive = true, onClick = onConfirm)
            }
        }
    }
}

/**
 * Edit one declared library: its **version** (typed, or picked from the repository's published versions), its
 * **configuration**, and its transitive **exclusions**, applied in one re-resolve; a local jar/aar has only the
 * configuration. On a phone it is a Material full-screen dialog (close, title and Save in the top bar, the form
 * below), since it is a form with several parts; on a wide screen the same form is a dialog card.
 *
 * Save is enabled once something differs from the declaration. A Maven dependency saves through [onSave]; a
 * local one through [onApplyConfiguration], which offers Undo afterwards.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EditDependencySheet(
    backend: IdeBackend,
    moduleName: String,
    node: UiDependencyNode,
    codeFont: FontFamily,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onSave: (version: String, scope: String, exclusions: List<String>) -> Unit,
    androidModule: Boolean = false,
    /** Saves a local library, whose only setting is its configuration. */
    onApplyConfiguration: ((String) -> Unit)? = null,
    /** "Remove from module" at the foot of the form; null leaves it out. */
    onRemove: (() -> Unit)? = null,
) {
    val state = rememberEditDependencyState(backend, moduleName, node)
    val save = {
        if (onApplyConfiguration != null) onApplyConfiguration(state.configuration)
        else onSave(state.trimmedVersion, state.configuration, state.parsedExclusions)
    }

    if (!expanded) {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            EditDependencyFullScreen(state, node, codeFont, androidModule, onDismiss, save, onRemove)
        }
        return
    }

    DropdownOverlay(visible = true, onDismiss = onDismiss, topPadding = 80.dp) {
        BoxWithConstraints {
            // Capped at the room the host gives it, so a tall form scrolls instead of overflowing.
            val maxCardHeight = maxHeight
            Column(
                Modifier.padding(horizontal = 12.dp).widthIn(max = 560.dp).fillMaxWidth()
                    .background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.xl)).border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.xl))
                    .heightIn(max = maxCardHeight)
                    .padding(horizontal = 24.dp, vertical = 20.dp),
            ) {
                Text(stringResource(Res.string.dep_edit_dependency), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    EditDependencyForm(state, node, codeFont, androidModule, onRemove)
                }
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
                    Button(onClick = save, enabled = state.changed) { Text(stringResource(Res.string.save)) }
                }
            }
        }
    }
}

/**
 * The phone layout of [EditDependencySheet]: Material's full-screen dialog, with close, the title and Save in
 * the top bar and the form below. Apart from the `Dialog` that hosts it so a snapshot can draw it without
 * opening a window of its own.
 */
@Composable
internal fun EditDependencyFullScreen(
    state: EditDependencyState,
    node: UiDependencyNode,
    codeFont: FontFamily,
    androidModule: Boolean,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButtonCa(CaIcons.close, stringResource(Res.string.close), onClick = onDismiss, boxSize = 48, iconSize = 22, tint = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(Res.string.dep_edit_dependency), color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 4.dp))
                TextButton(onClick = onSave, enabled = state.changed) {
                    Text(stringResource(Res.string.save), style = MaterialTheme.typography.labelLarge)
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                EditDependencyForm(state, node, codeFont, androidModule, onRemove)
            }
        }
    }
}

/**
 * The edit form shared by the full-screen and dialog layouts: what is being edited, then its version, its
 * configuration and its exclusions as labelled fields, the downloaded copies only when there are some, and
 * "Remove from module" last.
 */
@Composable
private fun EditDependencyForm(
    state: EditDependencyState,
    node: UiDependencyNode,
    codeFont: FontFamily,
    androidModule: Boolean,
    onRemove: (() -> Unit)?,
) {
    // What is being edited, as its row shows it.
    Row(Modifier.padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        DepBadge(node)
        Column(Modifier.weight(1f)) {
            Text(node.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium.copy(fontFamily = codeFont),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (node.local) depSubtitle(node).orEmpty() else node.group,
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }

    // A local jar/aar is its own files: no version to pick and no transitive graph to exclude from.
    if (!node.local) {
        SheetSection(stringResource(Res.string.dep_section_version))
        VersionField(state, codeFont)
    }

    SheetSection(stringResource(Res.string.dep_configuration))
    ConfigurationChoices(selected = state.configuration, androidModule = androidModule, onSelect = state::selectConfiguration, collapseRare = false)

    if (!node.local) {
        SheetSection(stringResource(Res.string.dep_section_exclusions))
        OutlinedTextField(
            value = state.exclusionsText,
            onValueChange = state::updateExclusions,
            modifier = Modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
            placeholder = { Text(stringResource(Res.string.dep_exclusions_hint), style = MaterialTheme.typography.bodyMedium) },
            supportingText = { Text(stringResource(Res.string.dep_exclusions_help)) },
        )
        // Storage housekeeping, not part of the declaration: only worth a section when there is something to delete.
        if (state.showDownloaded && state.cached.isNotEmpty()) {
            SheetSection(stringResource(Res.string.dep_section_downloaded))
            Text(stringResource(Res.string.dep_downloaded_help), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            DownloadedList(state.cached, activeVersion = node.version, codeFont = codeFont, onDelete = state::deleteCached)
        }
    }

    if (onRemove != null) {
        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        TextButton(onClick = onRemove, contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.padding(top = 8.dp)) {
            Icon(CaIcons.trash, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(Res.string.dep_remove_from_module), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * The version as a Material outlined field: type one, or open the menu of published versions (newest first,
 * the current one checked). A newer release than the declared one shows as a chip under the field.
 */
@Composable
private fun VersionField(state: EditDependencyState, codeFont: FontFamily) {
    var open by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fieldWidth = maxWidth
        OutlinedTextField(
            value = state.versionText,
            onValueChange = state::updateVersion,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
            placeholder = { Text(stringResource(Res.string.dep_version_hint)) },
            trailingIcon = {
                if (state.loadingVersions) CircularProgressIndicator(Modifier.size(18.dp), color = MaterialTheme.colorScheme.outline, strokeWidth = 2.dp)
                else if (state.versions.isNotEmpty()) IconButtonCa(
                    if (open) CaIcons.chevronUp else CaIcons.chevronDown, stringResource(Res.string.dep_section_version),
                    onClick = { open = !open }, boxSize = 40, iconSize = 20, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            supportingText = when {
                state.loadingVersions -> ({ Text(stringResource(Res.string.dep_loading_versions)) })
                state.versions.isEmpty() -> ({ Text(stringResource(Res.string.dep_versions_load_failed)) })
                else -> null
            },
        )
        // As wide as the field it belongs to, as Material's exposed dropdown is.
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.width(fieldWidth)) {
            state.versions.forEach { v ->
                val current = v == state.versionText
                DropdownMenuItem(
                    text = { Text(v, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont), color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface) },
                    trailingIcon = if (current) ({ Icon(CaIcons.check, stringResource(Res.string.dep_selected), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary) }) else null,
                    onClick = { state.updateVersion(v); open = false },
                )
            }
        }
    }
    state.newest?.let { newest -> if (state.updateAvailable && state.versionText != newest) {
        Spacer(Modifier.height(8.dp))
        UpdateHintChip(newest) { state.updateVersion(newest) }
    } }
}

/** A configuration's one-line explanation, or null for one the IDE does not describe (a plugin's own). */
@Composable
private fun configurationDescription(configuration: String): String? = when (configuration) {
    "implementation" -> stringResource(Res.string.dep_config_desc_implementation)
    "api" -> stringResource(Res.string.dep_config_desc_api)
    "compileOnly" -> stringResource(Res.string.dep_config_desc_compile_only)
    "runtimeOnly" -> stringResource(Res.string.dep_config_desc_runtime_only)
    "testImplementation" -> stringResource(Res.string.dep_config_desc_test)
    "natives" -> stringResource(Res.string.dep_config_desc_natives)
    DESUGARING_CONFIGURATION -> stringResource(Res.string.dep_config_desc_desugaring)
    else -> null
}

/** The configurations nearly every dependency uses, shown first; the rest wait behind "More configurations". */
private val COMMON_CONFIGURATIONS = listOf("implementation", "api", "compileOnly", "runtimeOnly")

/**
 * The configuration as a Material radio list: one choice among options that each need a word of explanation,
 * the Gradle name as written and what it means beneath it. The whole row is the target, and the group reads as
 * one to a screen reader. The rarer ones fold under "More configurations", open from the start when the current
 * one is among them.
 */
@Composable
private fun ConfigurationChoices(selected: String, androidModule: Boolean, onSelect: (String) -> Unit, collapseRare: Boolean = true) {
    val all = depConfigurations(androidModule, selected).let { if (selected in it) it else it + selected }
    val more = all.filter { it !in COMMON_CONFIGURATIONS }
    var showMore by remember { mutableStateOf(!collapseRare || selected in more) }
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        all.filter { it in COMMON_CONFIGURATIONS || showMore }.forEach { configuration ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.control))
                    .selectable(selected = configuration == selected, role = Role.RadioButton, onClick = { onSelect(configuration) })
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioButton(selected = configuration == selected, onClick = null)
                Column(Modifier.weight(1f)) {
                    Text(configuration, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                    configurationDescription(configuration)?.let {
                        Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (more.isNotEmpty() && !showMore) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.control)).clickable { showMore = true }
                    .padding(vertical = 12.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(20.dp).padding(start = 2.dp), contentAlignment = Alignment.Center) {
                    Icon(CaIcons.chevronDown, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(Res.string.dep_config_more), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    Text(more.joinToString(", "), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** A small section header inside the edit sheet. */
@Composable
private fun SheetSection(label: String) {
    Spacer(Modifier.height(14.dp))
    Text(label.uppercase(), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.eyebrow, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(6.dp))
}

/** The "↑ newest X" affordance shown when a newer release than the current version is published. */
@Composable
private fun UpdateHintChip(newest: String, onClick: () -> Unit) {
    Row(
        Modifier.background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(Ca.radius.pill))
            .clickable(remember { MutableInteractionSource() }, null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(CaIcons.chevronUp, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
        Text(newest, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * The versions of an artifact already downloaded to the shared cache, each with its size on disk and a
 * delete button. The version currently in use is highlighted and can't be deleted from here (a build needs
 * it); the rest are old downloads that can be removed to reclaim storage. Internally scrolls when long.
 */
@Composable
private fun DownloadedList(cached: List<UiCachedVersion>, activeVersion: String, codeFont: FontFamily, onDelete: (String) -> Unit) {
    Spacer(Modifier.height(8.dp))
    if (cached.isEmpty()) {
        Text(stringResource(Res.string.dep_downloaded_empty), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(vertical = 6.dp))
        return
    }
    // Clipped to its own shape before anything is drawn, so the in-use row's highlight follows the rounded
    // corners instead of painting square past them.
    Column(
        Modifier.fillMaxWidth().heightIn(max = 176.dp)
            .clip(RoundedCornerShape(Ca.radius.control))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
            .verticalScroll(rememberScrollState()),
    ) {
        cached.forEach { cv ->
            val active = cv.version == activeVersion
            Row(
                Modifier.fillMaxWidth().height(38.dp)
                    .background(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(cv.version, color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont), fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(formatBytes(cv.bytes), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                if (active) Text(stringResource(Res.string.dep_in_use), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 6.dp))
                else IconButtonCa(CaIcons.close, stringResource(Res.string.dep_delete_version_named, cv.version), onClick = { onDelete(cv.version) }, boxSize = 28, iconSize = 15, tint = MaterialTheme.colorScheme.outline)
            }
        }
    }
}

/** Human-readable byte size (B / KB / MB / GB), one decimal — matches the Storage screen's formatting. */
private fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "${round1(kb)} KB"
    val mb = kb / 1024.0
    if (mb < 1024) return "${round1(mb)} MB"
    return "${round1(mb / 1024.0)} GB"
}

private fun round1(v: Double): String {
    val scaled = (v * 10).roundToInt()
    return "${scaled / 10}.${scaled % 10}"
}

@Composable
private fun DialogButton(label: String, destructive: Boolean, onClick: () -> Unit) {
    val fill = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.surfaceContainerHighest
    val fg = if (destructive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.background(fill, RoundedCornerShape(Ca.radius.control)).clickable(interaction, null, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp),
    ) {
        Text(label, color = fg, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}
