package com.gokularun.atlas.task.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gokularun.atlas.R
import com.gokularun.atlas.ui.components.*
import com.gokularun.atlas.ui.theme.AtlasIcons
import com.gokularun.atlas.ui.theme.AtlasTheme
import com.gokularun.atlas.ui.theme.AtlasType
import com.gokularun.atlas.ui.theme.AtlasRadius
import com.gokularun.atlas.ui.theme.AtlasShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gokularun.atlas.memory.ui.Row
import com.gokularun.atlas.ui.MarkdownText
import com.gokularun.atlas.ui.Route

@Composable
internal fun TaskReportEntries(onReport: () -> Unit, onReplay: () -> Unit) {
    val c = AtlasTheme.colors
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().clip(AtlasShapes.Card).background(c.surface)
            .clickable(onClick = onReport).padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(AtlasIcons.Doc, null, Modifier.size(26.dp), tint = c.accent)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.report_title), style = AtlasType.BodyStrong, color = c.ink)
                Text(stringResource(R.string.report_entry_hint), style = AtlasType.Hint, color = c.ink2)
            }
            Icon(AtlasIcons.Chevron, null, Modifier.size(16.dp), tint = c.ink3)
        }
        Row(Modifier.fillMaxWidth().clip(AtlasShapes.Card).clickable(onClick = onReplay)
            .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(AtlasIcons.Route, null, Modifier.size(18.dp), tint = c.accent)
            Text(stringResource(R.string.playback_title), Modifier.weight(1f), style = AtlasType.Caption, color = c.accent)
            Icon(AtlasIcons.Chevron, null, Modifier.size(16.dp), tint = c.ink3)
        }
    }
}

@Composable
internal fun rememberReport(vm: TaskReportViewModel): Pair<Boolean, TaskReport?> {
    var loaded by remember(vm) { mutableStateOf(false) }
    var report by remember(vm) { mutableStateOf<TaskReport?>(null) }
    LaunchedEffect(vm) { report = withContext(Dispatchers.IO) { vm.load() }; loaded = true }
    return loaded to report
}

@Composable
fun TaskReportScreen(vm: TaskReportViewModel, onBack: () -> Unit, onReplay: (Int?) -> Unit, onTimeline: () -> Unit) {
    BackHandler(onBack = onBack)
    val (loaded, report) = rememberReport(vm)
    val c = AtlasTheme.colors
    PageBackground {
        Column(Modifier.fillMaxSize()) {
            TopBar(stringResource(R.string.report_title), AtlasIcons.Back, onBack, stringResource(R.string.back),
                right = { ReportExportMenu(vm.runId, report) })
            val r = report
            if (r == null) {
                if (loaded) EmptyNote(TimelineUi.EXPIRED_TEXT, Modifier.padding(top = 70.dp))
            } else LazyColumn(Modifier.fillMaxSize().testTag("report-scroll"),
                contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                item("document") {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(AtlasRadius.Bubble)).background(c.surface).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Text(r.header.goal, style = AtlasType.Title.copy(fontWeight = FontWeight.Bold), color = c.ink)
                        Row(Modifier.fillMaxWidth().clip(AtlasShapes.Tile).background(c.accentSoft).height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(3.dp).fillMaxHeight().background(c.accent))
                            Text(r.header.outcome, Modifier.weight(1f).padding(12.dp), style = AtlasType.Label, color = c.accent)
                            r.header.duration?.let { Text(it, Modifier.padding(end = 12.dp), style = AtlasType.Hint, color = c.ink2) }
                        }
                        if (r.header.criteria.isNotEmpty()) Text(r.header.criteria.joinToString(" · "), style = AtlasType.Caption, color = c.ink2)
                        if (r.answer.isBlank()) Text(stringResource(R.string.report_no_answer), style = AtlasType.Body, color = c.ink2)
                        else MarkdownText(TaskReportExport.displayMarkdown(r.answer, r.header.goal), AtlasType.Body.copy(color = c.ink, lineHeight = 25.sp), Modifier.fillMaxWidth(), reportStyle = true)
                    }
                }
                if (r.pages.isNotEmpty()) {
                    item("screens-heading") { Text(stringResource(R.string.report_screens), style = AtlasType.BodyStrong, color = c.ink) }
                    itemsIndexed(r.pages, key = { _, p -> "page-${p.screenshotId}" }) { _, page ->
                        Row(Modifier.fillMaxWidth().clip(AtlasShapes.Card).background(c.surface)
                            .clickable { onReplay(page.screenshotId) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            StaticPlaybackImage(vm, page.screenshotId, Modifier.size(46.dp, 72.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(page.title, style = AtlasType.BodyStrong, color = c.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(stringResource(R.string.report_view_step, page.stepIndex + 1), style = AtlasType.Hint, color = c.ink2)
                            }
                            Icon(AtlasIcons.Chevron, null, Modifier.size(14.dp), tint = c.ink3)
                        }
                    }
                }
                item("replay") { AtlasButton(stringResource(R.string.playback_title), { onReplay(null) }, Modifier.fillMaxWidth(), kind = ButtonKind.Primary) }
                item("timeline") { AtlasButton(stringResource(R.string.chat_view_process), onTimeline, Modifier.fillMaxWidth(), kind = ButtonKind.Tonal, size = ButtonSize.Small) }
                item("privacy") { Text(stringResource(R.string.report_local_note), style = AtlasType.Hint, color = c.ink2) }
            }
        }
    }
}
