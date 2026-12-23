package com.ikohub.mail

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ikohub.attempt
import com.ikohub.ui.kit.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val FULL_DATE = DateTimeFormatter.ofPattern("EEE, MMM d 'at' h:mm a", Locale.US)
private val FULL_DATE_YEAR = DateTimeFormatter.ofPattern("MMM d, yyyy 'at' h:mm a", Locale.US)

private fun fullDate(at: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
    val time = at.atZone(zone)
    return time.format(if (time.year == now.atZone(zone).year) FULL_DATE else FULL_DATE_YEAR)
}

/** One email. What the list already knows (subject, sender, summary) shows at once; the text follows. */
@Composable
internal fun MailReader(views: MailViews, id: Long, onBack: () -> Unit) {
    val context = LocalContext.current
    val link = MaterialTheme.colorScheme.primary
    var opened by remember(id) { mutableStateOf(views.read[id]) }
    var problem by remember(id) { mutableStateOf<String?>(null) }
    var cannotOpen by remember(id) { mutableStateOf<String?>(null) }
    var tries by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, tries) {
        if (opened != null) return@LaunchedEffect
        problem = null
        attempt {
            val text = views.source.one(id)
            MailOpened(text, withContext(Dispatchers.Default) { mailBlocks(text.body, link) })
        }.onSuccess { opened = it; views.read[id] = it }.onFailure { problem = mailProblem(it) }
    }
    val item = opened?.text?.item ?: remember(id) { views.find(id) }
    val start = remember(context) { { intent: Intent, failed: String -> attempt { context.startActivity(intent) }.onFailure { cannotOpen = failed }; Unit } }
    val links = remember(start) { object : UriHandler {
        override fun openUri(uri: String) = start(Intent(Intent.ACTION_VIEW, Uri.parse(uri)), "Nothing on this phone can open this link.")
    } }
    val openGmail: (() -> Unit)? = opened?.text?.gmail?.let { url -> { start(Intent(Intent.ACTION_VIEW, Uri.parse(url)), "Nothing on this phone can open Gmail links.") } }

    val scroll = rememberScrollState()
    var titleEnd by remember { mutableIntStateOf(Int.MAX_VALUE) }
    val past by remember { derivedStateOf { scroll.value > titleEnd } }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            HubIconButton(Glyphs.ArrowLeft, "Back to the list", onClick = onBack)
            Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                val shown = animateFloatAsState(if (past) 1f else 0f, HubMotion.fade(), label = "title")
                if (past) Text(item?.subject.orEmpty(), Modifier.graphicsLayer { alpha = shown.value }, style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            opened?.let { mail -> HubIconButton(Glyphs.Share, "Share") {
                start(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, mail.text.item.subject)
                    .putExtra(Intent.EXTRA_TEXT, sharedText(mail.text, views.clock())), null), "Nothing on this phone can share this.")
            } }
            openGmail?.let { HubIconButton(Glyphs.External, "Open in Gmail", onClick = it) }
        }
        CompositionLocalProvider(LocalUriHandler provides links) {
            SelectionContainer(Modifier.weight(1f)) {
                Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(start = HubSpace.gutter, end = HubSpace.gutter, bottom = HubSpace.xxl)) {
                    if (item != null) {
                        Text(item.subject, Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp).onSizeChanged { titleEnd = it.height }.semantics { heading() },
                            style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onBackground)
                        Sender(item, opened?.text?.from, views.clock())
                        if (item.level != null || item.deadline != null) InShort(item, views.clock())
                        Files(item.files)
                    }
                    cannotOpen?.let { HubNotice(it, Modifier.padding(top = HubSpace.m), action = "OK") { cannotOpen = null } }
                    problem?.let { HubNotice("$it The text could not be loaded.", Modifier.padding(top = HubSpace.l), action = "Retry") { tries++ } }
                    if (problem == null) Crossfade(opened, animationSpec = HubMotion.fade(), label = "body") { mail ->
                        if (mail == null) BodySkeleton() else Column(Modifier.padding(start = 4.dp, end = 4.dp, top = HubSpace.s)) {
                            if (mail.blocks.isEmpty()) HubEmpty(Glyphs.Image, "This email has no text", text = "It may be all pictures. Gmail shows them.",
                                action = openGmail?.let { "Open in Gmail" }, onAction = { openGmail?.invoke() })
                            else {
                                Blocks(mail.blocks)
                                openGmail?.let { HubButton("Open in Gmail", Modifier.padding(top = HubSpace.xl), HubButtonKind.Tonal, Glyphs.External, onClick = it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun sharedText(mail: MailText, now: Instant) = "${mail.item.subject}\n${mail.from}\n${fullDate(mail.item.at, now)}\n\n${mail.body}"

/** Two letters for the sender: "Housing & Residential Life" -> HR. */
internal fun initials(name: String): String = name.split(' ', '.', '@', '-').filter { it.firstOrNull()?.isLetterOrDigit() == true }
    .let { words -> if (words.size < 2) words.firstOrNull()?.take(1).orEmpty() else "${words[0].first()}${words[1].first()}" }.uppercase()

/** Who and when; a tap shows the address, which is what tells a real sender from a fake one. */
@Composable
private fun Sender(item: MailItem, from: String?, now: Instant) {
    val c = MaterialTheme.colorScheme
    var full by rememberSaveable(item.id) { mutableStateOf(false) }
    val address = from?.substringAfterLast('<', "")?.substringBefore('>')?.trim()?.ifEmpty { from }?.takeIf { it != item.sender }
    val turn = animateFloatAsState(if (full) 180f else 0f, HubMotion.move(), label = "turn")
    Row(Modifier.padding(top = HubSpace.s).fillMaxWidth().clip(HubShape.well)
        .clickable(enabled = address != null, onClickLabel = if (full) "Hide the address" else "Show the address", role = Role.Button) { full = !full }
        .heightIn(min = 60.dp).padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(HubShape.well).background(c.surfaceContainerHigh), contentAlignment = Alignment.Center) {
            Text(initials(item.sender), style = MaterialTheme.typography.titleSmall, color = c.onSurfaceVariant)
        }
        Column(Modifier.weight(1f).padding(horizontal = HubSpace.m)) {
            Text(item.sender, style = MaterialTheme.typography.titleSmall, color = c.onBackground, maxLines = if (full) 3 else 1, overflow = TextOverflow.Ellipsis)
            AnimatedVisibility(full && address != null, enter = expandVertically(HubMotion.move()) + fadeIn(HubMotion.fade()),
                exit = shrinkVertically(HubMotion.move()) + fadeOut(HubMotion.fadeOut())) {
                Text(address.orEmpty(), style = MaterialTheme.typography.bodySmall, color = c.onSurface)
            }
            Text("${item.mailbox} · ${fullDate(item.at, now)}", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (address != null) Glyph(Glyphs.ChevronDown, c.onSurfaceVariant, 18.dp, Modifier.graphicsLayer { rotationZ = turn.value })
    }
}

/** What the email comes down to, so the rest needn't be read. */
@Composable
private fun InShort(item: MailItem, now: Instant) {
    HubCard(Modifier.padding(top = HubSpace.s)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("In short", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            levelTone(item)?.let { HubPill(if (item.urgent) "urgent" else "important", it) }
        }
        if (item.summary.isNotEmpty()) Text(item.summary, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyLarge)
        item.deadline?.let {
            val due = dueLabel(it, now.atZone(ZoneId.systemDefault()).toLocalDate())
            HubPill(due.text, due.tone, Modifier.padding(top = 10.dp), Glyphs.Calendar)
        }
    }
}

private val PICTURE = Regex(""".*\.(?:png|jpe?g|gif|svg|webp|p7s|ics)$""", RegexOption.IGNORE_CASE)

/** Names only: the database keeps no files. Real documents first; logos and signatures are one line. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Files(files: List<String>) {
    if (files.isEmpty()) return
    val (small, real) = remember(files) { files.partition(PICTURE::matches) }
    val c = MaterialTheme.colorScheme
    FlowRow(Modifier.padding(top = HubSpace.m), horizontalArrangement = Arrangement.spacedBy(HubSpace.s), verticalArrangement = Arrangement.spacedBy(HubSpace.s)) {
        (real + if (small.size <= 1) small else emptyList()).forEach { File(Glyphs.Paperclip, it) }
        if (small.size > 1) File(Glyphs.Image, "${small.size} small files")
    }
    if (real.isNotEmpty()) Text("Attachments open in Gmail.", Modifier.padding(start = 4.dp, top = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
}

@Composable
private fun File(icon: Glyphs, name: String) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.clip(HubShape.well).background(c.surfaceContainer).padding(horizontal = 11.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, c.onSurfaceVariant, 15.dp); Spacer(Modifier.width(7.dp))
        Text(name, style = MaterialTheme.typography.bodySmall, color = c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Blocks(blocks: List<MailBlock>, quoted: Boolean = false) {
    val color = if (quoted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onBackground
    blocks.forEach { block ->
        when (block) {
            is MailBlock.Words -> Text(block.text, Modifier.padding(top = HubSpace.m), style = MaterialTheme.typography.bodyLarge, color = color)
            MailBlock.Rule -> HubRule(Modifier.padding(top = HubSpace.l, bottom = HubSpace.xs))
            is MailBlock.Quote -> Quoted(block)
        }
    }
}

@Composable
private fun Quoted(quote: MailBlock.Quote) {
    var open by rememberSaveable { mutableStateOf(quote.open) }
    val bar = MaterialTheme.colorScheme.outlineVariant
    Column(Modifier.padding(top = HubSpace.s).fillMaxWidth().animateContentSize(HubMotion.move())) {
        if (!quote.open) HubTextButton(if (open) "Hide earlier messages" else "Show earlier messages", Modifier.graphicsLayer { translationX = -12.dp.toPx() }) { open = !open }
        if (open) Column(Modifier.padding(start = 2.dp).drawBehind {
            drawLine(bar, Offset(0f, HubSpace.m.toPx()), Offset(0f, size.height), 2.dp.toPx())
        }.padding(start = 14.dp)) { Blocks(quote.blocks, quoted = true) }
    }
}

@Composable
private fun BodySkeleton() {
    Column(Modifier.padding(horizontal = 4.dp, vertical = HubSpace.l), verticalArrangement = Arrangement.spacedBy(11.dp)) {
        listOf(0.4f, 0.96f, 0.9f, 0.98f, 0.6f).forEach { HubSkeleton(Modifier.fillMaxWidth(it).height(13.dp), HubShape.small) }
    }
}
