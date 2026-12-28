package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.tvResultScrolling
import kotlinx.coroutines.launch

@Composable
internal fun ColumnScope.PrivacyPolicyScreen(back: () -> Unit) {
    val context = LocalContext.current
    val path = policyAsset(LocalResources.current.configuration.locales[0])
    val policy = remember(context, path) {
        fun read(asset: String) = context.assets.open(asset).bufferedReader().use { it.readText() }
        readPrivacyPolicy(read(path), read("privacy/metadata.json"))
    }
    var chapter by remember { mutableIntStateOf(0) }
    var lastDirectoryItem by remember { mutableIntStateOf(0) }
    val directory = remember { List(policy.chapters.size) { FocusRequester() } }
    val entryFocus = Modifier.focusOnFirstPlacement(directory.first())
    val bodyFocus = remember { FocusRequester() }
    val shellBack = LocalMobilePageBack.current
    val backFocus = remember { FocusRequester() }
    val directoryScroll = remember { ScrollState(0) }
    val bodyScroll = remember { ScrollState(0) }
    val scope = rememberCoroutineScope()
    val colours = LocalPrestoColours.current

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BenchmarkHeading(policy.title)
        for (detail in policy.details) PolicyText(detail, compact = true)
        if (policy.draft) BenchmarkNote(stringResource(R.string.settings_policy_draft), warning = true)
    }

    val contents: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            BenchmarkHeading(stringResource(R.string.settings_policy_contents))
            Column(Modifier.weight(1f).verticalScroll(directoryScroll).padding(horizontal = 5.dp, vertical = 5.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                policy.chapters.forEachIndexed { index, entry ->
                    PrestoSettingsRow(entry.title, null, index, Modifier
                        .focusRequester(directory[index])
                        .then(if (index == 0) entryFocus else Modifier)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            up = directory.getOrNull(index - 1) ?: FocusRequester.Cancel
                            down = directory.getOrNull(index + 1) ?: if (shellBack) FocusRequester.Default else backFocus
                            right = bodyFocus
                        }
                        .onFocusChanged { if (it.isFocused) lastDirectoryItem = index },
                        showChevron = false, highlighted = index == chapter,
                    ) {
                        chapter = index
                        scope.launch { bodyScroll.scrollTo(0) }
                    }
                }
            }
        }
    }
    val document: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.background(colours.surface, TvTokens.cardShape)
            .focusRequester(bodyFocus).focusProperties {
                left = directory[lastDirectoryItem]
                right = FocusRequester.Cancel
                up = FocusRequester.Cancel
                down = if (shellBack) FocusRequester.Default else backFocus
            }
            .tvResultScrolling(bodyScroll, focusWhenContentFits = true).padding(TvTokens.gutter),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val entry = policy.chapters[chapter]
            BenchmarkHeading(entry.title)
            for (paragraph in entry.paragraphs) PolicyText(paragraph)
        }
    }

    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        if (maxWidth >= 590.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
                contents(Modifier.weight(1f).fillMaxHeight())
                document(Modifier.weight(2f).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                contents(Modifier.weight(1f).fillMaxWidth())
                document(Modifier.weight(2f).fillMaxWidth())
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
        Text(stringResource(R.string.settings_policy_section, chapter + 1, policy.chapters.size), Modifier.weight(1f))
        if (!shellBack) {
            BenchmarkAction(stringResource(R.string.bench_back), back,
                Modifier.focusRequester(backFocus).focusProperties {
                    up = bodyFocus
                    left = directory[lastDirectoryItem]
                    down = FocusRequester.Cancel
                }, focusId = R.string.bench_back)
        }
    }
}

private val bold = Regex("""\*\*([^*]+)\*\*""")

@Composable
private fun PolicyText(line: String, compact: Boolean = false) {
    val contents = if (line.startsWith("- ")) "• " + line.removePrefix("- ") else line
    val prose = remember(contents) {
        buildAnnotatedString {
            if (contents.startsWith("*") && !contents.startsWith("**") && contents.endsWith("*")) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(contents.removeSurrounding("*")) }
            } else {
                var cursor = 0
                for (match in bold.findAll(contents)) {
                    append(contents.substring(cursor, match.range.first))
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(match.groupValues[1]) }
                    cursor = match.range.last + 1
                }
                append(contents.substring(cursor))
            }
        }
    }
    Text(prose, style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge)
}
