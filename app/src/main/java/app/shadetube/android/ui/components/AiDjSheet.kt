package app.shadetube.android.ui.components

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.TrendingDown
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.shadetube.android.R
import app.shadetube.android.core.AiDjCommentaryMode
import app.shadetube.android.smart.DjLiveState
import app.shadetube.android.smart.DjSourceMode
import app.shadetube.android.smart.DjSteerAction
import java.util.Locale

@Composable
fun AiDjHostOverlayCard(
    djState: DjLiveState,
    onOpenControls: () -> Unit,
    onNextVibe: () -> Unit,
    onSkipVoice: () -> Unit,
    onDismissText: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!djState.active && !djState.isLoadingBlock) return
    val block = djState.currentBlock
    val introText = djState.activeIntroText?.trim().orEmpty()

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .animateContentSize(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.32f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        tonalElevation = 4.dp,
        onClick = onOpenControls,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (djState.isSpeaking) Icons.Rounded.GraphicEq else Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = when {
                        djState.isSpeaking -> stringResource(R.string.ai_dj_speaking)
                        block != null -> stringResource(R.string.ai_dj_block_label, block.blockIndex.toString(), block.title)
                        else -> stringResource(R.string.ai_dj_on_air)
                    },
                    style = MaterialTheme.typography.labelMedium.copy(
                        lineHeight = 16.sp,
                        letterSpacing = 0.4.sp,
                    ),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (djState.isLoadingBlock) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(2.dp))
                }
                IconButton(
                    onClick = onNextVibe,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = stringResource(R.string.ai_dj_steer_next_vibe),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(19.dp),
                    )
                }
                if (introText.isNotEmpty()) {
                    IconButton(
                        onClick = onDismissText,
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }

            if (introText.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 156.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = introText,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        softWrap = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 2.dp),
                    )
                }
            } else if (block != null && block.subtitle.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = block.subtitle,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (djState.isSpeaking) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                        onClick = onSkipVoice,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.VolumeOff,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = stringResource(R.string.ai_dj_skip_intro),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                    letterSpacing = 0.2.sp,
                                ),
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AiDjLiveSheet(
    djState: DjLiveState,
    soundCloudEnabled: Boolean,
    onStartOrSteer: (DjSteerAction, String, DjSourceMode) -> Unit,
    onSetCommentaryMode: (AiDjCommentaryMode) -> Unit,
    onSkipVoice: () -> Unit,
    onSavePlaylist: () -> Unit,
    onStopDj: () -> Unit,
    onVoiceUnavailable: () -> Unit,
    onDismiss: () -> Unit,
) {
    var promptText by remember(djState.activePrompt) { mutableStateOf(djState.activePrompt) }
    var sourceMode by remember(djState.sourceMode) { mutableStateOf(djState.sourceMode) }
    val isRu = remember { Locale.getDefault().language.equals("ru", ignoreCase = true) }

    val speechLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (spoken.isNotEmpty()) {
                promptText = spoken
                onStartOrSteer(DjSteerAction.CUSTOM_PROMPT, spoken, sourceMode)
            }
        }
    }

    fun launchVoicePrompt() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (isRu) "ru-RU" else "en-US")
            putExtra(RecognizerIntent.EXTRA_PROMPT, if (isRu) "Скажите, какую музыку поставить…" else "Tell your AI DJ what to play…")
        }
        runCatching { speechLauncher.launch(intent) }
            .onFailure { onVoiceUnavailable() }
    }

    val quickPrompts = if (isRu) {
        listOf(
            "мрачное 125 BPM без вокала",
            "бодрый фокус для работы",
            "ночной атмосферный чилл",
            "ностальгия 2000-х",
        )
    } else {
        listOf(
            "dark 125 BPM no vocals",
            "upbeat deep focus",
            "late night atmospheric chill",
            "2000s nostalgic throwbacks",
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (djState.isSpeaking) Icons.Rounded.GraphicEq else Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(26.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (djState.active) stringResource(R.string.ai_dj_on_air) else stringResource(R.string.ai_dj_title),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    val cur = djState.currentBlock
                    if (cur != null) {
                        Text(
                            text = stringResource(R.string.ai_dj_block_label, cur.blockIndex.toString(), cur.title),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.ai_dj_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                }
                if (djState.isLoadingBlock) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }

            // Active DJ commentary card
            djState.currentBlock?.let { cur ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (cur.introLine.isNotBlank()) {
                            Text(
                                text = cur.introLine,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = cur.subtitle.ifBlank { "${(djState.energyLevel * 100).toInt()}% energy" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (djState.isSpeaking) {
                                TextButton(onClick = onSkipVoice) {
                                    Icon(Icons.AutoMirrored.Rounded.VolumeOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.ai_dj_skip_intro))
                                }
                            }
                        }
                        djState.upcomingBlock?.let { next ->
                            Text(
                                text = stringResource(R.string.ai_dj_up_next_block, next.title),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            // Quick on-the-fly steering buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    enabled = !djState.isLoadingBlock,
                    onClick = { onStartOrSteer(DjSteerAction.NEXT_VIBE, "", sourceMode) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.ai_dj_steer_next_vibe),
                        maxLines = 2,
                        textAlign = TextAlign.Center,
                        lineHeight = 16.sp,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FilledTonalButton(
                    enabled = !djState.isLoadingBlock,
                    onClick = { onStartOrSteer(DjSteerAction.MORE_LIKE_THIS, "", sourceMode) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.ThumbUp, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.ai_dj_steer_more_like),
                        maxLines = 2,
                        textAlign = TextAlign.Center,
                        lineHeight = 16.sp,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = !djState.isLoadingBlock,
                    onClick = { onStartOrSteer(DjSteerAction.ENERGY_DOWN, "", sourceMode) },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.TrendingDown, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.ai_dj_steer_energy_down), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    enabled = !djState.isLoadingBlock,
                    onClick = { onStartOrSteer(DjSteerAction.ENERGY_UP, "", sourceMode) },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.TrendingUp, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.ai_dj_steer_energy_up), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            // Free-form text + voice prompt input
            OutlinedTextField(
                value = promptText,
                onValueChange = { promptText = it },
                placeholder = { Text(stringResource(R.string.ai_dj_prompt_example)) },
                singleLine = true,
                leadingIcon = {
                    IconButton(onClick = ::launchVoicePrompt) {
                        Icon(
                            imageVector = Icons.Rounded.Mic,
                            contentDescription = stringResource(R.string.ai_dj_voice_input_cd),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                },
                trailingIcon = {
                    IconButton(
                        enabled = promptText.isNotBlank() && !djState.isLoadingBlock,
                        onClick = {
                            onStartOrSteer(DjSteerAction.CUSTOM_PROMPT, promptText.trim(), sourceMode)
                        },
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = stringResource(R.string.ai_dj_send_prompt),
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (promptText.isNotBlank() && !djState.isLoadingBlock) {
                            onStartOrSteer(DjSteerAction.CUSTOM_PROMPT, promptText.trim(), sourceMode)
                        }
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            // Quick prompt presets
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                quickPrompts.forEach { preset ->
                    FilterChip(
                        selected = promptText.equals(preset, ignoreCase = true),
                        onClick = {
                            promptText = preset
                            onStartOrSteer(DjSteerAction.CUSTOM_PROMPT, preset, sourceMode)
                        },
                        label = { Text(preset, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Quick Commentary Mode switcher (Voice+Text / Text Only / Music Only)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = if (djState.commentaryMode == AiDjCommentaryMode.VOICE_AND_TEXT) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        AiDjCommentaryMode.VOICE_AND_TEXT to R.string.ai_dj_mode_voice_text,
                        AiDjCommentaryMode.TEXT_ONLY to R.string.ai_dj_mode_text_only,
                        AiDjCommentaryMode.MUSIC_ONLY to R.string.ai_dj_mode_music_only,
                    ).forEach { (mode, res) ->
                        FilterChip(
                            selected = djState.commentaryMode == mode,
                            onClick = { onSetCommentaryMode(mode) },
                            label = { Text(stringResource(res)) },
                        )
                    }
                }
            }

            if (soundCloudEnabled) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = sourceMode == DjSourceMode.ALL_ENABLED,
                        onClick = { sourceMode = DjSourceMode.ALL_ENABLED },
                        label = { Text(stringResource(R.string.ai_dj_include_sc)) },
                    )
                    FilterChip(
                        selected = sourceMode == DjSourceMode.SOUNDCLOUD_ONLY,
                        onClick = { sourceMode = DjSourceMode.SOUNDCLOUD_ONLY },
                        label = { Text(stringResource(R.string.ai_dj_only_sc)) },
                    )
                    FilterChip(
                        selected = sourceMode == DjSourceMode.PRIMARY_ONLY,
                        onClick = { sourceMode = DjSourceMode.PRIMARY_ONLY },
                        label = { Text(stringResource(R.string.source_spotify) + " / " + stringResource(R.string.source_ytmusic)) },
                    )
                }
            }

            // Save set as playlist + Stop DJ
            if (djState.active) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onSavePlaylist,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ai_dj_save_playlist), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = { onStopDj(); onDismiss() }) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.ai_dj_stop))
                    }
                }
            }
        }
    }
}
