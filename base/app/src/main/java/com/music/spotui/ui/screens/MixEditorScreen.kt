/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui.screens

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import app.myspoti.automix.MixPlacement
import app.myspoti.automix.MixPlan
import app.myspoti.automix.MixPlanner
import app.myspoti.automix.TrackAnalysis
import app.myspoti.engine.R
import com.music.spotui.automix.AutoMix
import com.music.spotui.data.local.LocalPlaylists
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.data.local.MixEdit
import com.music.spotui.data.local.MixEdits
import com.music.spotui.di.Graph
import com.music.spotui.di.LocalPlayer
import com.music.spotui.ui.components.pressable
import com.music.spotui.ui.immersive.Immersive
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.roundToInt

/** The two tracks of one junction, resolved under the very identities they play under. */
internal object MixEditorTracks {
    fun resolve(playlistKey: String, idA: String, idB: String): Pair<LocalTrack, LocalTrack>? {
        val a = one(playlistKey, idA) ?: return null
        val b = one(playlistKey, idB) ?: return null
        return a to b
    }

    private fun one(playlistKey: String, identity: String): LocalTrack? = when {
        playlistKey.startsWith("local:") -> LocalPlaylists.playlists[playlistKey.removePrefix("local:")]
            ?.items?.firstOrNull { MixEdits.trackIdentity(Uri.parse(it.uri)) == identity }?.toTrack()
        playlistKey.startsWith("imported:") ->
            Graph.api.importedPlayableTrack(playlistKey.removePrefix("imported:"), identity)
        playlistKey == MixEdits.LIKED_KEY -> Graph.api.likedPlayableTrack(identity)
        else -> null
    }
}

/**
 * The Mix editor: one junction of a playlist, placed by hand — the outgoing song's waveform
 * with the transition window over its tail and its fade curve, the incoming song's waveform
 * and entry, the window in bars, the style, the DJ EQ for this pair, and a preview that plays
 * only the transition through the real player. Saving writes a [MixEdit]; the player prefers
 * it for this pair in this playlist until "Reset to auto" deletes it.
 */
@Composable
fun MixEditorScreen(navController: NavController, playlistKey: String, idA: String, idB: String) {
    val pair = remember(playlistKey, idA, idB) { MixEditorTracks.resolve(playlistKey, idA, idB) }
    if (pair == null) {
        LaunchedEffect(Unit) { navController.navigateUp() }
        return
    }
    val (trackA, trackB) = pair
    val existing = remember(playlistKey, idA, idB) { MixEdits.get(playlistKey, idA, idB) }

    var settled by remember { mutableIntStateOf(0) }
    var polls by remember { mutableIntStateOf(0) }
    var gaveUp by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    LaunchedEffect(round) { AutoMix.requestEditor(listOf(trackA.uri, trackB.uri)) { settled++ } }
    // The backstop only: every song settles itself now (analysed or refused, with its reason),
    // and a slow-but-progressing song may legitimately run past the old 45 s — the pair's own
    // worst case is two hard-bounded songs back to back on the pool.
    LaunchedEffect(round) { delay(300_000); gaveUp = true }

    // Reading polls re-reads the engine's answers as they land.
    val tick = polls
    val analysisA = AutoMix.analysis(trackA.uri)
    val analysisB = AutoMix.analysis(trackB.uri)
    val peaksA = AutoMix.peaks(trackA.uri)
    val peaksB = AutoMix.peaks(trackB.uri)
    val ready = analysisA != null && analysisB != null && peaksA != null && peaksB != null
    val failed = !ready && (settled >= 2 || gaveUp)
    LaunchedEffect(ready, failed) {
        if (!ready && !failed) while (true) { delay(300); polls++ }
    }

    // The status bar's inset is the screen's own to take: the shell insets nothing for this
    // destination, and without it the title row sits under the clock. The page colour is
    // drawn first, so it still runs under the status bar; only the content moves down.
    Column(Modifier.fillMaxSize().background(Immersive.Page).statusBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp)) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(50)).pressable(0.92f) { navController.navigateUp() },
            ) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.lbl_back), tint = Immersive.Text, modifier = Modifier.size(22.dp)) }
            Text(stringResource(R.string.mix_editor_title), color = Immersive.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 6.dp))
        }
        when {
            failed -> MixEditorFailed(trackA, trackB, analysisA, analysisB) {
                // The failed songs' refusals are forgotten and the pair is asked again: the
                // ready song settles at once, the failed one starts fresh at editor priority.
                if (analysisA == null) AutoMix.forgetRefusal(trackA.uri)
                if (analysisB == null) AutoMix.forgetRefusal(trackB.uri)
                settled = 0
                gaveUp = false
                round++
            }
            !ready -> {
                // The percentage is the work's own truth (the decoder's position, the
                // analyser's frames — see AutoMix.progressOf); while a song's total is
                // genuinely unknown the pair stays indeterminate rather than invent a number.
                val progressA = AutoMix.progressOf(trackA.uri)
                val progressB = AutoMix.progressOf(trackB.uri)
                val pairProgress = com.music.spotui.automix.AnalysisProgress.pair(progressA, progressB)
                Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (pairProgress != null) {
                        val current = if ((progressA ?: 0f) <= (progressB ?: 0f)) trackA else trackB
                        LinearProgressIndicator(
                            progress = { pairProgress },
                            color = Immersive.Accent,
                            trackColor = Immersive.Raised,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            stringResource(R.string.mix_analyzing_progress, current.title, (pairProgress * 100).toInt()),
                            color = Immersive.TextSecondary, fontSize = 14.sp,
                            modifier = Modifier.padding(top = 16.dp),
                        )
                    } else {
                        CircularProgressIndicator(color = Immersive.Accent)
                        Text(stringResource(R.string.mix_analyzing), color = Immersive.TextSecondary, fontSize = 14.sp,
                            modifier = Modifier.padding(top = 16.dp))
                    }
                }
            }
            else -> MixEditorBody(
                navController, playlistKey, idA, idB, trackA, trackB,
                analysisA!!, analysisB!!, peaksA!!, peaksB!!, existing,
            )
        }
    }
}

/** Which failure line the editor shows for a refused song: the engine's recorded reason, worded plainly. */
internal enum class MixFailureCopy { Generic, MobileData, Stalled, TooLong, NoStream, SourceError }

internal fun mixFailureCopy(reason: AutoMix.Reason?, detail: AutoMix.RefusalDetail?): MixFailureCopy = when {
    reason == AutoMix.Reason.MobileData -> MixFailureCopy.MobileData
    detail == AutoMix.RefusalDetail.Stalled -> MixFailureCopy.Stalled
    detail == AutoMix.RefusalDetail.TooLong -> MixFailureCopy.TooLong
    detail == AutoMix.RefusalDetail.NoStream -> MixFailureCopy.NoStream
    detail == AutoMix.RefusalDetail.SourceError -> MixFailureCopy.SourceError
    else -> MixFailureCopy.Generic
}

/** A song of the pair could not be analysed: said plainly, with the engine's own reason, and a way to try again. */
@Composable
private fun MixEditorFailed(trackA: LocalTrack, trackB: LocalTrack, analysisA: TrackAnalysis?, analysisB: TrackAnalysis?, onRetry: () -> Unit) {
    val bad = if (analysisA == null) trackA else trackB
    val copy = mixFailureCopy(AutoMix.missing(bad.uri), AutoMix.missingDetail(bad.uri))
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.mix_couldnt_title), color = Immersive.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(
            stringResource(
                when (copy) {
                    MixFailureCopy.MobileData -> R.string.mix_couldnt_mobile_data
                    MixFailureCopy.Stalled -> R.string.mix_couldnt_stalled
                    MixFailureCopy.TooLong -> R.string.mix_couldnt_too_long
                    MixFailureCopy.NoStream -> R.string.mix_couldnt_no_stream
                    MixFailureCopy.SourceError -> R.string.mix_couldnt_source
                    MixFailureCopy.Generic -> R.string.mix_couldnt_body
                },
                bad.title,
            ),
            color = Immersive.TextSecondary, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp),
        )
        Spacer(Modifier.height(20.dp))
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.clip(RoundedCornerShape(50)).background(Immersive.Accent)
                .pressable(0.95f) { onRetry() }
                .padding(horizontal = 22.dp, vertical = 12.dp),
        ) { Text(stringResource(R.string.mix_retry), color = Immersive.Page, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun MixEditorBody(
    navController: NavController,
    playlistKey: String, idA: String, idB: String,
    trackA: LocalTrack, trackB: LocalTrack,
    ra: TrackAnalysis, rb: TrackAnalysis,
    peaksA: FloatArray, peaksB: FloatArray,
    existing: MixEdit?,
) {
    val settings = remember { AutoMix.settings() }
    val barSecA = ra.tail?.let { 4 * it.period } ?: if (ra.bpm > 0) 240.0 / ra.bpm else 2.0
    val autoPlan = remember(ra, rb) { MixPlanner.planBounded(ra, rb, AutoMix.settings()) }

    var style by remember { mutableStateOf(existing?.style ?: autoPlan?.style ?: MixPlan.Style.FADE) }
    var bars by remember {
        mutableIntStateOf(existing?.bars ?: when (autoPlan?.style) {
            MixPlan.Style.BLEND -> (autoPlan.beats / 4).coerceIn(4, 32)
            MixPlan.Style.FADE -> (autoPlan.length / barSecA).roundToInt().coerceIn(4, 32)
            else -> 8
        })
    }
    var offset by remember {
        mutableIntStateOf(mixInitialOffset(existing, autoPlan?.endA, ra.contentEnd, barSecA))
    }
    var eq by remember { mutableStateOf(existing?.eq ?: AutoMix.djEq) }

    // The placement is one state however it is set: the stepper below and a drag across the
    // outgoing waveform both write [offset], and everything drawn (the window, the fade
    // curve, the summary) reads it back. [dragShift] is a drag's grip: how far the finger
    // sits from the window's end, kept for the whole drag so the window follows the finger
    // by the point it was taken hold of.
    var dragShift by remember { mutableStateOf(0.0) }

    val outcome = remember(style, bars, offset, eq, ra, rb) {
        MixPlanner.planCustomDiagnosed(ra, rb, style, bars, offset, eq, ra.contentStart, settings)
    }
    val plan = outcome.plan
    // A style is offered when it can be honoured at a middling window; the chosen window's own
    // fit is the plan above (and the note under the controls when it does not fit). The probe
    // is the diagnosed path, so a style that is not offered carries the planner's own reason.
    val diagnoses = remember(ra, rb) {
        MixPlan.Style.entries.associateWith { s ->
            MixPlanner.planCustomDiagnosed(ra, rb, s, 8, 0, eq, ra.contentStart, settings)
        }
    }
    val feasible = diagnoses.mapValues { it.value.plan != null }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Immersive.Gutter, vertical = 8.dp)) {
        Text(stringResource(R.string.mix_intro), color = Immersive.TextSecondary, fontSize = 13.sp)
        Spacer(Modifier.height(14.dp))
        SongHeader(trackA.title, trackA.artist, ra)
        Spacer(Modifier.height(8.dp))
        Waveform(
            peaksA, ra.duration, plan?.let { it.exitA to it.endA }, fadePlan = plan,
            onDragStart = { frac ->
                dragShift = (plan?.endA ?: MixPlacement.endTimeForOffset(ra, offset)) - frac * ra.duration
            },
            onDragTo = { frac ->
                val next = MixPlacement.offsetForEndTime(ra, frac * ra.duration + dragShift)
                if (next != offset) offset = next
            },
        )
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.mix_drag_hint), color = Immersive.TextSecondary, fontSize = 12.sp)
        Spacer(Modifier.height(14.dp))
        Waveform(peaksB, rb.duration, plan?.let { it.entryB to (it.entryB + it.length * it.speedB) }, fadePlan = null)
        Spacer(Modifier.height(8.dp))
        SongHeader(trackB.title, trackB.artist, rb)

        Spacer(Modifier.height(22.dp))
        // Style.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (s in MixPlan.Style.entries) {
                val label = stringResource(when (s) {
                    MixPlan.Style.BLEND -> R.string.mix_style_blend
                    MixPlan.Style.CUT -> R.string.mix_style_cut
                    MixPlan.Style.FADE -> R.string.mix_style_fade
                })
                val chosen = style == s
                val offered = feasible[s] == true
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(if (chosen) Immersive.Accent else Immersive.Raised)
                        .alpha(if (offered) 1f else 0.35f)
                        .pressable(0.95f, enabled = offered) { style = s }
                        .padding(horizontal = 18.dp, vertical = 9.dp),
                ) {
                    Text(label, color = if (chosen) Immersive.Page else Immersive.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        // What the chosen style does, in one plain line; it follows the selection.
        Text(
            stringResource(mixStyleCaptionRes(style)),
            color = Immersive.TextSecondary, fontSize = 12.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
        // Why a style is not offered, in the planner's own terms — only for the styles that
        // are greyed out, and nothing at all when every style is on the table.
        for (s in MixPlan.Style.entries) {
            val refusal = diagnoses.getValue(s).refusal ?: continue
            Text(
                mixRefusalText(s, refusal),
                color = Immersive.TextSecondary, fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Spacer(Modifier.height(18.dp))
        // The window's length in bars (a cut's length is its two beats).
        Stepper(
            label = stringResource(R.string.mix_bars, bars),
            enabled = style != MixPlan.Style.CUT,
            onMinus = { bars = (bars - 1).coerceAtLeast(4) },
            onPlus = { bars = (bars + 1).coerceAtMost(32) },
        )
        if (style == MixPlan.Style.CUT) Text(stringResource(R.string.mix_cut_note), color = Immersive.TextSecondary, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp))
        else Text(stringResource(R.string.mix_caption_bars), color = Immersive.TextSecondary, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(10.dp))
        // Where the window ends: the stepper steps how early it ends (0: at the song's end).
        Stepper(
            label = if (offset == 0) stringResource(R.string.mix_ends_at_end) else stringResource(R.string.mix_ends_early, offset),
            enabled = true,
            onMinus = { offset = (offset - 1).coerceAtLeast(0) },
            onPlus = { offset = (offset + 1).coerceAtMost(16) },
        )
        Text(stringResource(R.string.mix_caption_ends), color = Immersive.TextSecondary, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(14.dp))
        // The DJ EQ for this pair.
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.mix_eq_label), color = Immersive.Text, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Switch(checked = eq, onCheckedChange = { eq = it })
        }
        Text(stringResource(R.string.mix_caption_eq), color = Immersive.TextSecondary, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp))
        if (plan == null) {
            // The chosen window does not fit: the planner's own reason for these settings
            // when it gave one (on this path it always does), the general line otherwise.
            val refusal = outcome.refusal
            Text(
                if (refusal != null) mixRefusalText(style, refusal) else stringResource(R.string.mix_no_fit),
                color = Immersive.TextSecondary, fontSize = 13.sp,
                modifier = Modifier.padding(top = 10.dp),
            )
        } else {
            Text(plan.note, color = Immersive.TextTertiary, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
        }

        Spacer(Modifier.height(24.dp))
        if (!AutoMix.on) {
            Text(stringResource(R.string.mix_automix_off), color = Immersive.TextSecondary, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Immersive.Raised)
                    .pressable(0.95f) { AutoMix.set(true); LocalPlayer.autoMixChanged(true) }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            ) { Text(stringResource(R.string.mix_turn_on_automix), color = Immersive.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.height(12.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Immersive.Raised)
                    .alpha(if (plan != null && AutoMix.on) 1f else 0.4f)
                    .pressable(0.95f, enabled = plan != null && AutoMix.on) {
                        val p = plan ?: return@pressable
                        val startMs = (max(ra.contentStart, p.exitA - 2 * barSecA) * 1000).toLong()
                        LocalPlayer.previewTransition(trackA, trackB, p, startMs)
                    }
                    .padding(horizontal = 22.dp, vertical = 12.dp),
            ) { Text(stringResource(R.string.mix_preview), color = Immersive.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Immersive.Accent)
                    .alpha(if (plan != null) 1f else 0.4f)
                    .pressable(0.95f, enabled = plan != null) {
                        MixEdits.set(playlistKey, idA, idB, MixEdit(style, bars, offset, eq))
                        navController.navigateUp()
                    }
                    .padding(horizontal = 22.dp, vertical = 12.dp),
            ) { Text(stringResource(R.string.mix_save), color = Immersive.Page, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
        }
        if (existing != null) {
            Spacer(Modifier.height(14.dp))
            Text(
                stringResource(R.string.mix_reset_auto), color = Immersive.Accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).pressable(0.95f) {
                    MixEdits.clear(playlistKey, idA, idB)
                    navController.navigateUp()
                }.padding(6.dp),
            )
        }
        // The end of the scroll must clear the shell's floating bottom chrome (the mini
        // player over the tab bar) in full: at the old 28 dp the Preview and Save buttons
        // came to rest half under the mini player.
        Spacer(Modifier.height(mixEditorBottomReserve()))
    }
}

/** A song's name, artist, and what the analysis says: BPM, Camelot key, duration. */
@Composable
private fun SongHeader(title: String, artist: String, a: TrackAnalysis) {
    val camelot = if (a.key >= 0) MixPlanner.camelot(a.key).let { (n, major) -> "$n${if (major) "B" else "A"}" } else "—"
    val bpm = if (a.steady || a.bpm == a.bpm.roundToInt().toDouble()) "${a.bpm.roundToInt()}" else String.format("%.1f", a.bpm)
    val duration = "${(a.duration / 60).toInt()}:${String.format("%02d", (a.duration % 60).toInt())}"
    Column {
        Text(title, color = Immersive.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        if (artist.isNotBlank()) Text(artist, color = Immersive.TextSecondary, fontSize = 13.sp, maxLines = 1)
        Text(stringResource(R.string.mix_header_stats, bpm, camelot, duration), color = Immersive.Accent, fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 3.dp))
    }
}

/**
 * The editor's opening placement ("Ends N bars early"): a saved edit's own offset first, so a
 * saved mix reopens exactly where it was left; else where the automatic plan ends; else the
 * song's end (0). One derivation for the body's state and its test.
 */
internal fun mixInitialOffset(existing: MixEdit?, autoEndA: Double?, contentEnd: Double, barSec: Double): Int =
    existing?.endBarOffset
        ?: autoEndA?.let { ((contentEnd - it) / barSec).roundToInt().coerceIn(0, MixPlacement.MAX_END_OFFSET) }
        ?: 0

/** The caption under the style row: what the chosen style does, worded from the planner's own behaviour. */
internal fun mixStyleCaptionRes(style: MixPlan.Style): Int = when (style) {
    MixPlan.Style.BLEND -> R.string.mix_caption_style_blend
    MixPlan.Style.CUT -> R.string.mix_caption_style_cut
    MixPlan.Style.FADE -> R.string.mix_caption_style_fade
}

/**
 * What the Classic bottom bar measures above the navigation-bar inset: the mini player's
 * 54 dp card, a 4 dp gap and the 58 dp tab strip (MainBottomNavigation) — 116 dp — cleared
 * here with the same 140 dp the app's own over-chrome notices use (HiddenSongUndo).
 */
internal val MixEditorClassicChrome = 140.dp

/**
 * The room the editor's scroll keeps at its end so its last controls rest clear of the
 * shell's bottom chrome: in the Immersive look the shell's own documented reserve
 * ([Immersive.BottomChrome], the figure every Immersive page pads by); in Classic the
 * navigation-bar inset plus [MixEditorClassicChrome].
 */
internal fun mixEditorBottomReserveFor(immersive: Boolean, navigationBarInset: Dp, immersiveReserve: Dp): Dp =
    if (immersive) immersiveReserve else navigationBarInset + MixEditorClassicChrome

@Composable
internal fun mixEditorBottomReserve(): Dp = mixEditorBottomReserveFor(
    immersive = com.music.spotui.ui.navigation.isImmersive(),
    navigationBarInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
    immersiveReserve = Immersive.BottomChrome,
)

/** A BPM as the editor prints it: whole when it is whole, one decimal otherwise. */
internal fun mixBpmText(bpm: Double): String =
    if (bpm == bpm.roundToInt().toDouble()) "${bpm.roundToInt()}" else String.format("%.1f", bpm)

/** A greyed-out style's reason, worded from the planner's own refusal — the cause is the planner's; only the words are here. */
@Composable
private fun mixRefusalText(style: MixPlan.Style, refusal: MixPlanner.CustomRefusal): String {
    val label = stringResource(when (style) {
        MixPlan.Style.BLEND -> R.string.mix_style_blend
        MixPlan.Style.CUT -> R.string.mix_style_cut
        MixPlan.Style.FADE -> R.string.mix_style_fade
    })
    return when (refusal) {
        is MixPlanner.CustomRefusal.TempoTooFar -> stringResource(
            R.string.mix_reason_tempo, label, mixBpmText(refusal.bpmA), mixBpmText(refusal.bpmB),
            (refusal.stretch * 100).roundToInt(), (refusal.limit * 100).roundToInt(),
        )
        MixPlanner.CustomRefusal.NoBars -> stringResource(R.string.mix_reason_no_bars, label)
        MixPlanner.CustomRefusal.WindowPassed -> stringResource(R.string.mix_reason_window_passed, label)
        MixPlanner.CustomRefusal.NoTailGrid -> stringResource(R.string.mix_reason_no_tail_grid, label)
        MixPlanner.CustomRefusal.NoHeadGrid -> stringResource(R.string.mix_reason_no_head_grid, label)
        MixPlanner.CustomRefusal.HalfDoubleTime -> stringResource(R.string.mix_reason_half_double, label)
        MixPlanner.CustomRefusal.WindowFit -> stringResource(R.string.mix_reason_window_fit, label)
        MixPlanner.CustomRefusal.BTooShort -> stringResource(R.string.mix_reason_b_too_short, label)
    }
}

/**
 * One song's waveform: its peaks, the transition [window] (seconds, of [durationSec])
 * highlighted, and — for the outgoing song — the plan's own fade curve over the window.
 * With [onDragTo] the waveform is the placement drag surface: horizontal drags report the
 * finger's position as a share of the song, and the window's end carries a handle.
 */
@Composable
private fun Waveform(
    peaks: FloatArray, durationSec: Double, window: Pair<Double, Double>?, fadePlan: MixPlan?,
    onDragStart: ((Float) -> Unit)? = null, onDragTo: ((Float) -> Unit)? = null,
) {
    val base = Immersive.TextSecondary.copy(alpha = 0.55f)
    val accent = Immersive.Accent
    val dragStart = rememberUpdatedState(onDragStart)
    val dragTo = rememberUpdatedState(onDragTo)
    val dragModifier = if (onDragTo != null) {
        Modifier.pointerInput(durationSec) {
            detectHorizontalDragGestures(
                onDragStart = { pos -> dragStart.value?.invoke(if (size.width > 0) pos.x / size.width else 0f) },
                onHorizontalDrag = { change, _ -> dragTo.value?.invoke(if (size.width > 0) change.position.x / size.width else 0f) },
            )
        }
    } else Modifier
    Canvas(Modifier.fillMaxWidth().height(64.dp).then(dragModifier)) {
        if (durationSec <= 0 || peaks.isEmpty()) return@Canvas
        val w = size.width
        val h = size.height
        val mid = h / 2
        val winL = window?.let { (it.first / durationSec).toFloat() * w } ?: -1f
        val winR = window?.let { (it.second / durationSec).toFloat() * w } ?: -1f
        if (window != null) drawRect(accent.copy(alpha = 0.14f), topLeft = Offset(winL, 0f), size = Size(winR - winL, h))
        val barW = w / peaks.size
        for (i in peaks.indices) {
            val x = i * barW
            val inWin = window != null && x >= winL && x <= winR
            val amp = peaks[i] * (h / 2 - 2)
            drawLine(if (inWin) accent else base, Offset(x, mid - amp), Offset(x, mid + amp),
                strokeWidth = (barW * 0.7f).coerceAtLeast(1f))
        }
        if (fadePlan != null && window != null) {
            val path = Path()
            val steps = 32
            for (s in 0..steps) {
                val x01 = s / steps.toDouble()
                val gain = fadePlan.levels(x01).gainA
                val px = winL + (winR - winL) * (s / steps.toFloat())
                val py = (h * (1 - gain)).toFloat()
                if (s == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            drawPath(path, accent, style = Stroke(width = 2.dp.toPx()))
        }
        if (onDragTo != null && window != null) {
            // The drag handle: the window's end edge, with a grip at its middle. The grip is
            // clamped inside the waveform: when the window ends at the song's end, its edge
            // IS the canvas's edge, and a grip centred there would be drawn half outside.
            val grip = 5.dp.toPx()
            val hx = winR.coerceIn(grip, (w - grip).coerceAtLeast(grip))
            drawLine(accent, Offset(hx, 0f), Offset(hx, h), strokeWidth = 2.dp.toPx())
            drawCircle(accent, radius = grip, center = Offset(hx, mid))
        }
    }
}

/** A − label + row: the bars and placement steppers. Minus steps the value the label reads down. */
@Composable
private fun Stepper(label: String, enabled: Boolean, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.4f)) {
        Text(label, color = Immersive.Text, fontSize = 15.sp, modifier = Modifier.weight(1f))
        StepperButton(Icons.Rounded.Remove, enabled, onMinus)
        Spacer(Modifier.size(8.dp))
        StepperButton(Icons.Rounded.Add, enabled, onPlus)
    }
}

@Composable
private fun StepperButton(icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(36.dp).clip(RoundedCornerShape(50)).background(Immersive.Raised)
            .pressable(0.92f, enabled = enabled, onClick = onClick),
    ) { Icon(icon, contentDescription = null, tint = Immersive.Text, modifier = Modifier.size(18.dp)) }
}
