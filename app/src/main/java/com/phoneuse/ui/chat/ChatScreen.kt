package com.phoneuse.ui.chat

import com.phoneuse.i18n.tr
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.agent.ActionRecorder
import com.phoneuse.app.ChatCard
import com.phoneuse.chat.Attachment
import com.phoneuse.chat.MessageRole
import com.phoneuse.files.AttachmentStore
import com.phoneuse.phone.NotificationStore
import com.phoneuse.proactive.ProactiveSystem
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.today.TodayLoader
import com.phoneuse.today.TodaySummary
import com.phoneuse.today.TodayTile
import com.phoneuse.ui.fold.FoldLayoutPolicy
import com.phoneuse.ui.home.runNudgeAction
import com.phoneuse.ui.theme.FastTag
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import com.phoneuse.voice.TtsHelper
import kotlinx.coroutines.launch
import java.time.ZonedDateTime

/** Where the chat pane sits in the fold layouts (FoldLayoutPolicy). */
enum class ChatPaneLayout {
    NORMAL,

    /** Beside the unfolded result pane: the pane's card is not repeated in the conversation. */
    BESIDE_RESULT,

    /** A small window beside the app being operated (board UnfoldedSplit): progress header and the current request only. */
    PROGRESS,
}

@Composable
fun ChatScreen(
    vm: ChatViewModel,
    current: Long?,
    attach: AttachActions,
    model: String,
    fast: Boolean,
    showMenuButton: Boolean,
    onMenu: () -> Unit,
    onModelChip: () -> Unit,
    input: TextFieldValue,
    onInput: (TextFieldValue) -> Unit,
    onAppendSpeech: (String) -> Unit,
    modifier: Modifier = Modifier,
    memoryIds: Set<Long>? = null,
    onForgetMemory: (Long) -> Unit = {},
    memoryTexts: Set<String>? = null,
    onRestoreMemory: (com.phoneuse.chat.ForgottenMemory) -> Unit = {},
    onOpenMemory: () -> Unit = {},
    layout: ChatPaneLayout = ChatPaneLayout.NORMAL,
    onOpenDigest: () -> Unit = {},
    paneState: ChatPaneState = remember { ChatPaneState() },
) {
    val c = pu
    val messages by vm.messages.collectAsState()
    val conversations by vm.conversations.collectAsState()
    val live by vm.live.collectAsState()
    val running by vm.running.collectAsState()
    val runningHere by vm.runningHere.collectAsState()
    val active by vm.activeConversation.collectAsState()
    val streaming by vm.streamingText.collectAsState()
    val liveSteps by vm.liveSteps.collectAsState()
    val liveSearches by vm.liveSearches.collectAsState()
    val card by vm.cardHere.collectAsState()
    val anyCard by vm.card.collectAsState()
    val pending by vm.pending.collectAsState()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { AttachmentStore(context) }
    var attachOpen by paneState::attachOpen
    val focus = remember { FocusRequester() }
    var focusRequest by remember { mutableStateOf(0) }
    LaunchedEffect(focusRequest) {
        if (focusRequest > 0) runCatching { focus.requestFocus() }
    }

    // Record & Replay (Perekam Langkah Layar)
    val isRecording by ActionRecorder.isRecording.collectAsState()
    val recordedSteps by ActionRecorder.stepCount.collectAsState()
    val serviceConnected by PhoneUseAccessibilityService.connected.collectAsState()
    var showSaveDialog by remember { mutableStateOf(false) }
    var workflowName by remember { mutableStateOf("") }

    // Text-to-Speech (suara balasan AI otomatis)
    val tts = remember { TtsHelper(context) }
    var ttsEnabled by remember { mutableStateOf(true) }
    var awaitingReply by remember { mutableStateOf(false) }
    var lastSpokenId by remember { mutableStateOf<Long?>(null) }
    DisposableEffect(tts) {
        onDispose { tts.shutdown() }
    }
    LaunchedEffect(live, runningHere) {
        if (live || runningHere) awaitingReply = true
    }
    LaunchedEffect(current, messages, live) {
        val newest = messages.lastOrNull()
        if (
            !live &&
            awaitingReply &&
            newest != null &&
            newest.conversationId == current &&
            newest.role == MessageRole.ASSISTANT &&
            newest.id != lastSpokenId
        ) {
            lastSpokenId = newest.id
            awaitingReply = false
            tts.speak(newest.text)
        }
    }

    val home = current == null && messages.isEmpty()
    val listState = paneState.listState(current)
    val followKey = Triple(current, messages.lastOrNull()?.id, live)
    val reveal = paneState.reveal
    LaunchedEffect(followKey, reveal) {
        if (paneState.follow.shouldFollow(followKey) && !home) listState.animateScrollToItem(0)
        val newest = messages.lastOrNull()
        if (reveal != null && reveal == current && !live && newest?.conversationId == reveal && newest.role == MessageRole.ASSISTANT) {
            paneState.reveal = null
            withFrameNanos { }
            revealNewestStart(listState)
        }
    }

    fun submit() {
        val t = input.text
        if (t.isBlank() && pending.isEmpty()) return
        tts.stop()
        when {
            vm.send(t) -> {
                awaitingReply = true
                onInput(TextFieldValue(""))
                attachOpen = false
            }
            pending.isNotEmpty() && (running || card != null) ->
                Toast.makeText(context, tr("You can send photos and files when the current task finishes", "사진과 파일은 지금 작업이 끝나면 보낼 수 있어요"), Toast.LENGTH_SHORT).show()
            runningHere -> Toast.makeText(context, tr("Your instruction is still here. Try Send again when the task finishes.", "지시가 입력창에 남아 있어요. 작업이 끝나면 다시 보내 주세요."), Toast.LENGTH_SHORT).show()
            running -> Toast.makeText(context, tr("You can send when the task in the other chat finishes", "다른 대화의 작업이 끝나면 보낼 수 있어요"), Toast.LENGTH_SHORT).show()
        }
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Simpan Rekaman Alur") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Tercatat $recordedSteps langkah. Beri nama agar AI bisa mengulanginya saat diminta.",
                        fontSize = 13.5.sp,
                    )
                    OutlinedTextField(
                        value = workflowName,
                        onValueChange = { workflowName = it },
                        singleLine = true,
                        placeholder = { Text("Contoh: Kirim Laporan") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val saved = ActionRecorder.stopAndSave(context, workflowName)
                        showSaveDialog = false
                        val label = workflowName.trim().ifEmpty { "Workflow" }
                        workflowName = ""
                        val msg = if (saved > 0) {
                            "Tersimpan: $label ($saved langkah)"
                        } else {
                            "Tidak ada langkah yang terekam."
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    },
                ) {
                    Text("Simpan")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        ActionRecorder.cancelRecording()
                        showSaveDialog = false
                        workflowName = ""
                        Toast.makeText(context, "Rekaman dibatalkan", Toast.LENGTH_SHORT).show()
                    },
                ) {
                    Text("Batal")
                }
            },
        )
    }

    val progress = layout == ChatPaneLayout.PROGRESS
    Column(modifier.fillMaxSize().background(c.bg)) {
        if (progress) {
            ProgressHeader(onStop = {
                tts.stop()
                vm.stop()
            })
        } else {
            TopBar(
                model = model,
                fast = fast,
                showMenuButton = showMenuButton,
                ttsEnabled = ttsEnabled,
                onToggleTts = {
                    ttsEnabled = !ttsEnabled
                    tts.isEnabled = ttsEnabled
                    if (!ttsEnabled) tts.stop()
                },
                isRecording = isRecording,
                onToggleRecord = {
                    if (isRecording) {
                        showSaveDialog = true
                    } else if (!serviceConnected) {
                        Toast.makeText(
                            context,
                            "Aktifkan layanan Aksesibilitas OpenPhoneUse dulu di Pengaturan HP.",
                            Toast.LENGTH_LONG
