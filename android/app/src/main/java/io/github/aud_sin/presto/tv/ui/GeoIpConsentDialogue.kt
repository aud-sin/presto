package io.github.aud_sin.presto.tv.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.geoip.GeoIpConsentState
import io.github.aud_sin.presto.tv.tvResultScrolling

internal fun shouldShowGeoIpNotice(state: GeoIpConsentState?, skipped: Boolean, requested: Boolean): Boolean =
    state != null && state != GeoIpConsentState.GRANTED && (requested || !skipped && state == GeoIpConsentState.UNDECIDED)

@Composable
internal fun GeoIpConsentDialogue(dismiss: () -> Unit, decline: () -> Unit, agree: () -> Unit, policy: () -> Unit) {
    val context = LocalContext.current
    var unavailableLink by remember { mutableStateOf<String?>(null) }

    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            unavailableLink = url
        }
    }

    Dialog(onDismissRequest = dismiss) {
        val mobile = LocalMobileCompatibility.current
        val focus = remember { FocusRequester() }
        var waiting by remember { mutableStateOf(true) }
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth()
            .background(LocalPrestoColours.current.surface, TvTokens.dialogueShape).padding(TvTokens.gutter)
            .onGloballyPositioned { if (!mobile && waiting) waiting = !focus.requestFocus() },
            verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            BenchmarkHeading(stringResource(R.string.settings_geoip_title))
            Column(Modifier.weight(1f, fill = false).fillMaxWidth()
                .tvResultScrolling(rememberScrollState(), focusWhenContentFits = false).padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                Text(stringResource(R.string.geoip_notice))
                BenchmarkAction(stringResource(R.string.geoip_terms), { open("https://freeipapi.com/terms") })
                BenchmarkAction(stringResource(R.string.geoip_provider_policy), { open("https://freeipapi.com/privacy") })
                BenchmarkAction(stringResource(R.string.geoip_presto_policy), policy)
                unavailableLink?.let { SmallResultNote(stringResource(R.string.geoip_link_unavailable, it)) }
            }
            AdaptiveConfirmActions(stringResource(R.string.geoip_decline), stringResource(R.string.geoip_agree),
                decline, agree, focus)
        }
    }
}
