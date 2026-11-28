package com.phoneuse.ui.chat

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
import com.phoneuse.chat.MessageRole
import com.phoneuse.files.AttachmentStore
import com.phoneuse.i18n.tr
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
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        ActionRecorder.startRecording(context)
                        Toast.makeText(
                            context,
                            "Merekam! Keluar aplikasi, praktikkan langkahnya, lalu kembali & tekan ⏹️.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                },
                onMenu = onMenu,
                onModelChip = onModelChip,
                onNewChat = {
                    tts.stop()
                    awaitingReply = false
                    vm.newChat()
                },
            )
        }

        if (isRecording) {
            RecordingBanner(
                stepCount = recordedSteps,
                onSave = { showSaveDialog = true },
                onCancel = {
                    ActionRecorder.cancelRecording()
                    Toast.makeText(context, "Rekaman dibatalkan", Toast.LENGTH_SHORT).show()
                },
            )
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (home) {
                val notifications = remember { NotificationStore.get(context) }
                val notificationVersion by notifications.changes.collectAsState()
                val tilesLoaded = remember { booleanArrayOf(false) }
                val tiles by produceState(emptyList<TodayTile>(), notificationVersion) {
                    if (tilesLoaded[0]) kotlinx.coroutines.delay(TILES_DEBOUNCE_MS)
                    tilesLoaded[0] = true
                    value = try {
                        val now = ZonedDateTime.now()
                        TodaySummary.build(now, TodayLoader.load(context, now))
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
                val proactive = remember { ProactiveSystem.get(context) }
                val nudgeLog by proactive.log.entries.collectAsState()
                HomeContent(
                    latest = conversations.firstOrNull(),
                    onQuickAction = { qa ->
                        onInput(TextFieldValue(qa.prompt, TextRange(qa.prompt.length)))
                        focusRequest++
                    },
                    onContinue = { vm.select(it) },
                    modifier = Modifier.fillMaxSize(),
                    tiles = tiles,
                    tileActions = TodayTileActions(
                        onParcel = {
                            onInput(TextFieldValue(TodaySummary.PARCEL_PROMPT, TextRange(TodaySummary.PARCEL_PROMPT.length)))
                            focusRequest++
                        },
                        onDigest = onOpenDigest,
                        onEvent = { item ->
                            if (!vm.startCardPrompt(tr("Show my ${item.time} event today as a card", "오늘 ${item.time} 일정 카드로 보여줘"))) {
                                Toast.makeText(context, tr("You can do that when the current task finishes", "지금 작업이 끝나면 할 수 있어요"), Toast.LENGTH_SHORT).show()
                            }
                        },
                    ),
                    nudgeLog = nudgeLog,
                    onNudgeAction = { sent, action -> runNudgeAction(context, sent.dedupeKey, action) { vm.startCardPrompt(it) } },
                    onNudgeClose = { proactive.ignored(it.dedupeKey) },
                )
            } else {
                MessageList(
                    if (progress) FoldLayoutPolicy.latestExchange(messages) else messages,
                    live, streaming, liveSteps, listState, Modifier.fillMaxSize(),
                    liveSearches = liveSearches,
                    memoryIds = memoryIds,
                    onForgetMemory = onForgetMemory,
                    memoryTexts = memoryTexts,
                    onRestoreMemory = onRestoreMemory,
                    onOpenMemory = onOpenMemory,
                    paneCardKey = if (layout == ChatPaneLayout.BESIDE_RESULT) FoldLayoutPolicy.resultCard(messages)?.key else null,
                    onCardPrompt = { text ->
                        if (!vm.sendCardPrompt(text)) Toast.makeText(context, tr("You can do that when the current task finishes", "지금 작업이 끝나면 할 수 있어요"), Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom))
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AnimatedVisibility(
                visible = card != null,
                enter = fadeIn() + slideInVertically { it / 3 },
                exit = fadeOut() + slideOutVertically { it / 3 },
            ) {
                var shown by remember { mutableStateOf<ChatCard?>(null) }
                card?.let { shown = it }
                shown?.let { ChatCardView(it, onAnswer = { id, text -> vm.answer(id, text) }) }
            }
            if (running && !runningHere) {
                OtherRunBanner(asking = anyCard != null && card == null, onShow = { active?.let { vm.select(it) } })
            }
            if (pending.isNotEmpty() || attach.busy()) {
                PendingAttachments(
                    pending,
                    busy = attach.busy(),
                    onRemove = { a ->
                        vm.detach(a)
                        scope.launch { store.discard(listOf(a)) }
                    },
                )
            }
            AnimatedVisibility(
                visible = attachOpen,
                enter = fadeIn() + slideInVertically { it / 3 },
                exit = fadeOut() + slideOutVertically { it / 3 },
            ) {
                AttachSheet(attach)
            }
            Composer(
                conversationId = current,
                value = input,
                onValueChange = onInput,
                onAppendSpeech = { spoken ->
                    tts.stop()
                    onAppendSpeech(spoken)
                },
                placeholder = when {
                    card is ChatCard.Confirm -> tr("Say here if you want it different", "다르게 하려면 여기에 말해요")
                    card is ChatCard.Ask -> tr("You can type another answer", "다른 답을 써도 돼요")
                    progress && runningHere -> tr("Instruct differently", "다르게 지시")
                    runningHere -> tr("You can instruct while I work", "작업 중에도 지시할 수 있어요")
                    attachOpen || pending.isNotEmpty() -> tr("Ask with the photo", "사진과 함께 물어보기")
                    home -> tr("Ask me anything", "무엇이든 말해 주세요")
                    else -> tr("Message or task", "메시지 또는 할 일")
                },
                running = runningHere,
                showMic = card !is ChatCard.Confirm,
                onSend = { submit() },
                onStop = {
                    tts.stop()
                    vm.stop()
                },
                focusRequester = focus,
                attachOpen = attachOpen,
                onAttach = { attachOpen = !attachOpen },
                hasAttachments = pending.isNotEmpty(),
            )
        }
    }
}

@Composable
private fun RecordingBanner(
    stepCount: Int,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    val c = pu
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(c.dangerSoft)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            "🔴 Merekam ($stepCount langkah)",
            Modifier.weight(1f),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = c.danger,
        )
        Text(
            "Batal",
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onCancel)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            fontSize = 13.sp,
            color = c.textSub,
        )
        Text(
            "Simpan",
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onSave)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = c.danger,
        )
    }
}

@Composable
private fun TopBar(
    model: String,
    fast: Boolean,
    showMenuButton: Boolean,
    ttsEnabled: Boolean,
    onToggleTts: () -> Unit,
    isRecording: Boolean,
    onToggleRecord: () -> Unit,
    onMenu: () -> Unit,
    onModelChip: () -> Unit,
    onNewChat: () -> Unit,
) {
    val c = pu
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(start = 6.dp, end = 6.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showMenuButton) IconBtn(PuIcons.Menu, tr("Conversations", "대화 목록"), onMenu) else Spacer(Modifier.width(44.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Row(
                Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(17.dp))
                    .clickable(role = Role.Button, onClick = onModelChip)
                    .semantics { contentDescription = tr("Model: ${modelDisplayName(model)}${if (fast) ", fast mode" else ""}. Change", "모델: ${modelDisplayName(model)}${if (fast) ", 빠른 모드" else ""}. 바꾸기") }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    modelChipName(model),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (fast) FastTag()
                Icon(PuIcons.ChevronDown, null, tint = c.textSub, modifier = Modifier.size(14.dp))
            }
        }
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .clickable(role = Role.Button, onClick = onToggleRecord),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (isRecording) "⏹️" else "🔴", fontSize = 16.sp)
        }
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .clickable(role = Role.Button, onClick = onToggleTts),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (ttsEnabled) "🔊" else "🔇", fontSize = 18.sp)
        }
        IconBtn(PuIcons.Plus, tr("New chat", "새 대화"), onNewChat)
    }
}

@Composable
private fun ProgressHeader(onStop: () -> Unit) {
    val c = pu
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(start = 18.dp, end = 12.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentDot()
        Spacer(Modifier.width(10.dp))
        Text(tr("Operating another app", "다른 앱 조작 중"), Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 1)
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.dangerSoft)
                .clickable(role = Role.Button, onClickLabel = tr("Stop task", "작업 중단"), onClick = onStop)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(c.danger))
            Text(tr("Stop", "중단"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.danger)
        }
    }
}

@Composable
private fun OtherRunBanner(asking: Boolean, onShow: () -> Unit) {
    val c = pu
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.liveBg)
            .clickable(role = Role.Button, onClick = onShow)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentDot()
        Spacer(Modifier.width(10.dp))
        Text(
            if (asking) tr("A question is waiting in another chat", "다른 대화에서 답을 기다리고 있어요") else tr("Working in another chat", "다른 대화에서 작업 중이에요"),
            Modifier.weight(1f),
            fontSize = 13.5.sp,
            color = c.liveText,
        )
        Text(tr("View", "보기"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = c.liveText)
    }
}

private suspend fun revealNewestStart(state: LazyListState) {
    val info = state.layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == 0 } ?: return
    val viewport = info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
    if (viewport <= 0 || item.size <= viewport) return
    state.scrollToItem(0, item.size - viewport)
}

private const val TILES_DEBOUNCE_MS = 2_000L
