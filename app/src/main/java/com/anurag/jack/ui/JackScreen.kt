package com.anurag.jack.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.anurag.jack.chat.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anurag.jack.ui.theme.*
import kotlinx.coroutines.launch
import com.anurag.jack.engine.ModelLoadState

@Composable
fun JackScreen(importPanel: @Composable () -> Unit = {}, modelState: ModelLoadState = ModelLoadState.Offline,
    chat: ConversationState = ConversationState(), onSend: (String) -> Boolean = { false }, onStop: () -> Unit = {}) {
    val modelLabel = when (modelState) {
        ModelLoadState.Offline -> "Offline"
        is ModelLoadState.Loading -> "Loading"
        is ModelLoadState.Ready -> "Ready · on device"
        is ModelLoadState.Generating -> "Responding"
        is ModelLoadState.Error -> "Error"
    }
    var draft by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    var followLatest by rememberSaveable { mutableStateOf(true) }
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    val keyboardHeight = WindowInsets.ime.getBottom(LocalDensity.current)
    val viewportEnd by remember { derivedStateOf { listState.layoutInfo.viewportEndOffset } }
    val showLatest by remember { derivedStateOf { !followLatest && listState.canScrollForward } }
    val userScroll = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Positive content movement is a deliberate move towards older messages.
                if (source == NestedScrollSource.UserInput && available.y > 0f) followLatest = false
                return Offset.Zero
            }
        }
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val messages = chat.messages
    val canSend = modelState is ModelLoadState.Ready && !chat.generating
    fun send() {
        if (canSend && onSend(draft.trim())) { draft = ""; followLatest = true }
    }
    LaunchedEffect(dragging) { if (dragging) followLatest = false }
    LaunchedEffect(listState) {
        snapshotFlow { listState.canScrollForward to listState.isScrollInProgress }.collect { (canForward, moving) ->
            if (!canForward && !moving) followLatest = true
        }
    }
    LaunchedEffect(messages.size, messages.lastOrNull()?.text, modelState, followLatest, keyboardHeight, viewportEnd) {
        // A trailing sentinel reveals the END of a response taller than the viewport.
        // Merely targeting the last message aligns its beginning and hides later chunks.
        if (messages.isNotEmpty() && followLatest && !dragging)
            listState.scrollToItem(messages.size)
    }
    Scaffold(
        containerColor = Midnight,
        snackbarHost = { SnackbarHost(snackbar) },
        modifier = Modifier.fillMaxSize().imePadding(),
        bottomBar = {
            Column(Modifier.navigationBarsPadding().fillMaxWidth().testTag("message-composer").padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it },
                        modifier = Modifier.weight(1f).testTag("message-input"),
                        placeholder = { Text("Message JACK…", fontSize = 14.sp) },
                        shape = RoundedCornerShape(24.dp), maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() })
                    )
                    FilledTonalIconButton(onClick = { scope.launch { snackbar.showSnackbar("Voice coming soon") } }, modifier = Modifier.size(48.dp)) {
                        LineIcon(microphone = true)
                    }
                    if (chat.generating) FilledTonalButton(onClick = onStop, modifier = Modifier.height(48.dp)
                        .semantics { contentDescription = "Stop generation" }) { Text("Stop") }
                    else FilledIconButton(onClick = { send() }, enabled = canSend && draft.isNotBlank(), modifier = Modifier.size(48.dp)) {
                        LineIcon(microphone = false)
                    }
                }
                Text("ON-DEVICE AI  ·  PRIVATE CONVERSATION", Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp), color = Muted, fontSize = 9.sp, letterSpacing = 1.4.sp)
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).background(Brush.verticalGradient(listOf(Color(0xFF101D30), Midnight, Midnight)))) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().align(Alignment.TopCenter)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("J A C K", fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                        Text("YOUR PERSONAL AI", color = Muted, fontSize = 9.sp, letterSpacing = 2.sp)
                    }
                    Row(Modifier.border(1.dp, Color(0xFF304056), CircleShape).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(Modifier.size(6.dp).background(Color(0xFFE5B975), CircleShape))
                        Text(modelLabel, color = Muted, fontSize = 11.sp)
                    }
                }
                importPanel()
                chat.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 24.dp)) }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    // Keep the composer and conversation usable on small screens and with the IME open.
                    val compact = maxHeight < 420.dp
                    Column(Modifier.fillMaxSize()) {
                        if (!compact) {
                            AiOrb(Modifier.size(164.dp).align(Alignment.CenterHorizontally))
                            Text("A little space. A lot of possibility.", Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp), color = Muted, fontSize = 12.sp)
                            Spacer(Modifier.height(24.dp))
                        }
                        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("CONVERSATION", color = Muted, fontSize = 10.sp, letterSpacing = 2.sp)
                            Text("On-device chat", color = Muted, fontSize = 10.sp)
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()
                                .nestedScroll(userScroll).testTag("conversation-list"),
                                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                if (messages.isEmpty()) item {
                                    Text("Load a model to start a private conversation.", color = Muted, fontSize = 13.sp)
                                }
                                itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
                                    MessageBubble(message, Modifier.testTag("chat-message-$index"))
                                }
                                item(key = "conversation-end") { Spacer(Modifier.fillMaxWidth().height(1.dp).testTag("chat-end")) }
                            }
                            if (showLatest) FilledTonalButton(onClick = { followLatest = true },
                                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).testTag("latest-messages")) {
                                Text("Latest messages")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = if (message.fromUser) Alignment.End else Alignment.Start) {
        val label = when {
            message.fromUser -> "YOU"
            message.status == MessageStatus.ERROR -> if (message.text.isEmpty()) "SYSTEM · RESPONSE ERROR" else "JACK · PARTIAL / ERROR"
            message.status == MessageStatus.INCOMPLETE -> if (message.text.isEmpty()) "SYSTEM · INCOMPLETE / OUTPUT LIMIT" else "JACK · INCOMPLETE / OUTPUT LIMIT"
            message.text.isEmpty() -> "STATUS · ${if (message.status == MessageStatus.STOPPED) "STOPPED" else "GENERATING"}"
            message.status == MessageStatus.STOPPED -> "JACK · STOPPED"
            message.status == MessageStatus.STREAMING -> "JACK · RESPONDING"
            else -> "JACK · ON DEVICE"
        }
        Text(label, color = if (message.fromUser) Muted else ElectricBlue, fontSize = 9.sp, letterSpacing = 1.5.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))
        Box(Modifier.fillMaxWidth(if (message.fromUser) .86f else .94f)
            .background(if (message.fromUser) Color(0xFF19364C) else Panel, RoundedCornerShape(20.dp, 20.dp, if (message.fromUser) 4.dp else 20.dp, if (message.fromUser) 20.dp else 4.dp))
            .border(1.dp, if (message.fromUser) Color(0xFF2C536B) else Color(0xFF203047), RoundedCornerShape(20.dp, 20.dp, if (message.fromUser) 4.dp else 20.dp, if (message.fromUser) 20.dp else 4.dp))
            .padding(16.dp)) {
            Text(message.text.ifEmpty { when (message.status) {
                MessageStatus.ERROR -> "No response generated."
                MessageStatus.STOPPED -> "Stopped before text was generated."
                MessageStatus.INCOMPLETE -> "Output limit reached before readable text was generated."
                else -> "Generating…"
            } }, fontSize = 14.sp, lineHeight = 22.sp)
        }
    }
}

@Composable
private fun AiOrb(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "Orb breathing")
    val pulse by transition.animateFloat(.93f, 1.06f, infiniteRepeatable(tween(2800, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "Pulse")
    Canvas(modifier.semantics { contentDescription = "JACK glowing blue orb" }) {
        val radius = size.minDimension * .29f
        drawCircle(Brush.radialGradient(listOf(ElectricBlue.copy(alpha = .18f), Color.Transparent), radius = size.minDimension * .5f), radius = size.minDimension * .5f * pulse)
        drawCircle(ElectricBlue.copy(alpha = .12f), radius * 1.44f * pulse, style = Stroke(1.dp.toPx()))
        drawCircle(ElectricBlue.copy(alpha = .28f), radius * 1.22f, style = Stroke(1.dp.toPx()))
        drawCircle(Brush.radialGradient(listOf(Color(0xFFE4FAFF), Color(0xFF74D6FF), Color(0xFF237CC5), Color(0xFF10305C)), center = center - Offset(radius * .3f, radius * .35f), radius = radius * 1.65f), radius * pulse)
        drawArc(Color(0xFFB6ECFF).copy(alpha = .65f), 200f, 100f, false, topLeft = center - Offset(radius * .8f, radius * .8f), size = androidx.compose.ui.geometry.Size(radius * 1.6f, radius * 1.6f), style = Stroke(1.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
private fun LineIcon(microphone: Boolean) {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(22.dp).semantics { contentDescription = if (microphone) "Microphone: voice coming soon" else "Send message" }) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        if (microphone) {
            drawRoundRect(tint, Offset(w * .36f, h * .08f), androidx.compose.ui.geometry.Size(w * .28f, h * .5f), androidx.compose.ui.geometry.CornerRadius(w * .14f), style = Stroke(stroke))
            drawArc(tint, 0f, 180f, false, Offset(w * .2f, h * .24f), androidx.compose.ui.geometry.Size(w * .6f, h * .5f), style = Stroke(stroke, cap = StrokeCap.Round))
            drawLine(tint, Offset(w * .5f, h * .74f), Offset(w * .5f, h * .92f), stroke, StrokeCap.Round)
        } else {
            drawLine(tint, Offset(w * .18f, h * .5f), Offset(w * .82f, h * .5f), stroke, StrokeCap.Round)
            drawLine(tint, Offset(w * .53f, h * .2f), Offset(w * .83f, h * .5f), stroke, StrokeCap.Round)
            drawLine(tint, Offset(w * .53f, h * .8f), Offset(w * .83f, h * .5f), stroke, StrokeCap.Round)
        }
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun JackPreview() { JACKTheme { JackScreen() } }



