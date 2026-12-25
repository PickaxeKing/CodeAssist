package dev.ide.ui.screens

import dev.ide.ui.itemsKeyed
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.components.PrimaryButton
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.add
import dev.ide.ui.generated.resources.close
import dev.ide.ui.generated.resources.dep_built_in
import dev.ide.ui.generated.resources.dep_remove_repo
import dev.ide.ui.generated.resources.dep_repo_invalid
import dev.ide.ui.generated.resources.dep_repo_name_hint
import dev.ide.ui.generated.resources.dep_repo_url_hint
import dev.ide.ui.generated.resources.dep_repositories
import dev.ide.ui.generated.resources.dep_repo_quick_add
import dev.ide.ui.generated.resources.dep_repo_err_address
import dev.ide.ui.generated.resources.dep_repo_err_duplicate
import dev.ide.ui.generated.resources.dep_repo_warn_http
import dev.ide.ui.generated.resources.dep_repositories_subtitle
import dev.ide.ui.generated.resources.remove
import org.jetbrains.compose.resources.stringResource

// The repositories a module resolves from: the list, the suggestions and the field that adds one.

@Composable
internal fun RepositoriesContent(backend: IdeBackend, codeFont: FontFamily, modifier: Modifier = Modifier, fillHeight: Boolean = false) {
    val state = rememberRepositoriesState(backend)

    Column(modifier) {
        Text(stringResource(Res.string.dep_repositories), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(Res.string.dep_repositories_subtitle), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        // On a phone sheet the list flexes to fill the sheet (weight) so the add-fields below stay pinned
        // above the keyboard and never squish; on the desktop card it keeps its natural, capped height.
        val listMod = if (fillHeight) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth().heightIn(max = 240.dp)
        LazyColumn(listMod) {
            itemsKeyed(state.repositories, key = { it.url }) { r -> RepoRow(r) { state.remove(r.url) } }
        }
        // The well-known ones, one tap each: nobody should have to remember JitPack's address.
        val suggestions = state.suggestions
        if (suggestions.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(Res.string.dep_repo_quick_add), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                suggestions.forEach { s -> SuggestedRepoChip(s.name) { state.addSuggestion(s) } }
            }
        }
        Spacer(Modifier.height(12.dp))
        // add a custom repository
        RepoField(stringResource(Res.string.dep_repo_name_hint), state.name, codeFont, state::updateName)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { RepoField(stringResource(Res.string.dep_repo_url_hint), state.url, codeFont, state::updateUrl) }
            PrimaryButton(stringResource(Res.string.add), onClick = state::add, icon = CaIcons.plus)
        }
        val error = state.error
        val message = when {
            error is RepositoryError.NotAnAddress -> stringResource(Res.string.dep_repo_err_address)
            error is RepositoryError.Duplicate -> stringResource(Res.string.dep_repo_err_duplicate, error.name)
            error is RepositoryError.Rejected -> stringResource(Res.string.dep_repo_invalid)
            state.insecure -> stringResource(Res.string.dep_repo_warn_http)
            else -> null
        }
        if (message != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                message,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** A well-known repository offered as a one-tap add. */
@Composable
private fun SuggestedRepoChip(name: String, onAdd: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.height(32.dp).clip(CircleShape).border(1.dp, c.outlineVariant, CircleShape)
            .clickable(onClick = onAdd).padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(CaIcons.plus, null, Modifier.size(14.dp), tint = c.primary)
        Text(name, color = c.onSurface, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun RepoRow(repo: dev.ide.ui.backend.UiRepository, onRemove: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // A built-in one is locked in place; one the user added carries its initial.
        val tone = if (repo.builtin) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary
        Box(Modifier.size(28.dp).background(tone.copy(alpha = 0.16f), RoundedCornerShape(Ca.radius.xs)), contentAlignment = Alignment.Center) {
            if (repo.builtin) Icon(CaIcons.lock, null, Modifier.size(15.dp), tint = tone)
            else Text(
                repo.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = tone, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(repo.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(repo.url, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!repo.builtin) IconButtonCa(CaIcons.close, stringResource(Res.string.dep_remove_repo, repo.name), onClick = onRemove, boxSize = 28, iconSize = 16, tint = MaterialTheme.colorScheme.outline)
        else Text(stringResource(Res.string.dep_built_in), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun RepoField(hint: String, value: String, codeFont: FontFamily, onChange: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control)).padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(hint, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(value, onChange, singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface, fontFamily = codeFont),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth())
        }
    }
}
