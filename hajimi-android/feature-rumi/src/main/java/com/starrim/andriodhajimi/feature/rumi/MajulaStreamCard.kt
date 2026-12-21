package com.starrim.andriodhajimi.feature.rumi

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

private val MAJULA_TAGS = listOf("想法", "复盘", "状态", "身体")

/**
 * 「如蜜 Majula」篝火速记流：
 * 3 秒极简记录、可选二维心情/精力刻度、温柔 7/30 天复盘曲线、关键词与标签回看，
 * 以及与已配对电脑的加密增量同步入口。所有内容只落在本地 SQLCipher 加密库，
 * Notion 保持可选，绝不自动外发。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun MajulaStreamCard(
    repository: RumiRepository,
    privacyShieldEnabled: Boolean,
    syncTransport: (suspend (sinceMs: Long, entriesJson: String) -> Result<String>)?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val allEntries by repository.majulaEntries.collectAsState(initial = emptyList())
    val photos by repository.majulaPhotos.collectAsState(initial = emptySet())
    var day by remember { mutableStateOf<LocalDate?>(null) }
    var history by remember { mutableStateOf(false) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    val zone = ZoneId.systemDefault()
    val anniversaries = remember(allEntries, today, zone) { previousAnniversaries(allEntries, today, zone) }
    var query by remember { mutableStateOf("") }
    var tagFilter by remember { mutableStateOf<String?>(null) }
    val searchResults by remember(query) { repository.searchMajulaEntries(query) }
        .collectAsState(initial = emptyList())
    val visibleEntries = remember(searchResults, tagFilter, day, history, anniversaries, zone) {
        val historicIds = if (history) anniversaries.map { it.uuid }.toSet() else emptySet()
        searchResults.filter {
            (tagFilter == null || it.tag == tagFilter) && (day == null || it.writtenOn(zone) == day) &&
                (!history || it.uuid in historicIds)
        }
    }
    var pageSize by remember(query, tagFilter, day, history) { mutableIntStateOf(10) }
    var trendDays by remember { mutableIntStateOf(7) }

    var content by remember { mutableStateOf("") }
    var selectedTag by remember { mutableStateOf(MAJULA_TAGS.first()) }
    var moodScore by remember { mutableIntStateOf(0) }
    var energyScore by remember { mutableIntStateOf(0) }
    var wellnessNote by remember { mutableStateOf("") }
    var wellnessExpanded by remember { mutableStateOf(false) }
    var editingUuid by remember { mutableStateOf<String?>(null) }
    var originalTitle by remember { mutableStateOf("") }
    var image by remember { mutableStateOf<ByteArray?>(null) }
    var removedPhoto by remember { mutableStateOf(false) }
    var processing by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<String?>(null) }
    val hasPhoto = image != null || (!removedPhoto && photos.contains(editingUuid))
    val editor = remember { BringIntoViewRequester() }
    var saving by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var syncMessage by remember { mutableStateOf<String?>(null) }

    // 隐私护盾展开状态：默认收起；离开组件或护盾开关变化时立即重新收起。
    var inputRevealed by remember { mutableStateOf(false) }
    var revealedUuid by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(privacyShieldEnabled) {
        inputRevealed = false
        revealedUuid = null
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, privacyShieldEnabled) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                inputRevealed = false
                revealedUuid = null
                if (privacyShieldEnabled) query = ""
            }
            if (event == Lifecycle.Event.ON_RESUME) today = LocalDate.now()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            inputRevealed = false
            revealedUuid = null
        }
    }

    fun resetEditor() {
        image = null
        removedPhoto = false
        originalTitle = ""
        content = ""
        selectedTag = MAJULA_TAGS.first()
        moodScore = 0
        energyScore = 0
        wellnessNote = ""
        wellnessExpanded = false
        editingUuid = null
        inputRevealed = false
    }

    fun beginEdit(entry: MajulaEntryEntity) {
        if (saving || processing) return
        image = null
        removedPhoto = false
        originalTitle = entry.title.takeUnless { it == entry.content.replace('\n', ' ').take(24) }.orEmpty()
        editingUuid = entry.uuid
        content = entry.content
        selectedTag = entry.tag.ifBlank { MAJULA_TAGS.first() }
        moodScore = entry.moodScore.coerceIn(0, 5)
        energyScore = entry.energyScore.coerceIn(0, 5)
        wellnessNote = entry.wellnessNote
        wellnessExpanded = entry.wellnessNote.isNotBlank()
        inputRevealed = true
        scope.launch { withFrameNanos { }; editor.bringIntoView() }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            processing = true
            scope.launch {
                try {
                    image = RumiPhotoCodec.read(context.contentResolver, uri)
                    removedPhoto = false
                    inputRevealed = true
                } catch (_: Exception) {
                    Toast.makeText(context, "无法读取这张照片，请换一张", Toast.LENGTH_SHORT).show()
                } finally {
                    processing = false
                }
            }
        }
    }

    fun submit() {
        val cleaned = content.trim().ifBlank { if (hasPhoto) "照片" else "" }
        if (cleaned.isBlank()) {
            Toast.makeText(context, "写下一句话再记录就好", Toast.LENGTH_SHORT).show()
            return
        }
        if (saving || processing) return
        saving = true
        scope.launch {
            runCatching {
                val editing = editingUuid
                if (editing == null) {
                    repository.saveQuickMajulaEntry(
                        content = cleaned,
                        photo = image,
                        tag = selectedTag,
                        moodScore = moodScore,
                        energyScore = energyScore,
                        wellnessNote = wellnessNote,
                    )
                } else {
                    repository.updateMajulaEntry(
                        uuid = editing,
                        content = cleaned,
                        title = originalTitle,
                        photo = image,
                        removePhoto = removedPhoto,
                        tag = selectedTag,
                        moodScore = moodScore,
                        energyScore = energyScore,
                        wellnessNote = wellnessNote,
                    )
                }
            }.onSuccess {
                val wasEditing = editingUuid != null
                resetEditor()
                Toast.makeText(
                    context,
                    if (wasEditing) "这一笔已经更新" else "已记在本地加密速记里",
                    Toast.LENGTH_SHORT,
                ).show()
            }.onFailure {
                Toast.makeText(context, "保存失败，草稿已保留", Toast.LENGTH_SHORT).show()
            }
            saving = false
        }
    }

    fun performSync() {
        val transport = syncTransport
        if (transport == null) {
            Toast.makeText(context, "请先在首页完成电脑配对，再同步速记", Toast.LENGTH_SHORT).show()
            return
        }
        if (syncing) return
        syncing = true
        scope.launch {
            syncMessage = repository.syncMajulaWithPc(transport)
                .fold(
                    onSuccess = { it },
                    onFailure = { it.message ?: "这次没有连上电脑，稍后再试就好" },
                )
            syncing = false
        }
    }

    val gentleSummary = remember(allEntries, trendDays) {
        RoutineChartMath.buildGentleTrend(
            entries = allEntries,
            windowDays = trendDays,
            endDateKey = LocalDate.now().toString(),
        )
    }

    val paperBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f))
    val flatElevation = CardDefaults.cardElevation(defaultElevation = 0.dp)

    toDelete?.let { id ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("删除这条速记？") },
            text = { Text("本机照片将一并移除，文字删除会在下次同步时传到电脑。") },
            confirmButton = {
                TextButton(onClick = {
                    toDelete = null
                    scope.launch {
                        runCatching { repository.softDeleteMajulaEntry(id) }
                            .onSuccess { if (editingUuid == id) resetEditor() }
                            .onFailure { Toast.makeText(context, "未能删除，请重试", Toast.LENGTH_SHORT).show() }
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("取消") } },
        )
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = paperBorder,
        elevation = flatElevation,
        shape = RoundedCornerShape(18.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "随手记",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "本机加密 · 按需同步文字",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (syncTransport != null) {
                    OutlinedButton(
                        onClick = ::performSync,
                        enabled = !syncing,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        HajimiIcon(
                            imageVector = Icons.Rounded.FileUpload,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (syncing) "同步中" else "同步到电脑",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            if (syncMessage != null) {
                Text(
                    text = syncMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            Text(
                text = if (editingUuid == null) "此刻想记下什么？" else "编辑速记",
                modifier = Modifier.bringIntoViewRequester(editor),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val draftVisible = !privacyShieldEnabled || inputRevealed
            if (!draftVisible) {
                PrivacyMaskedBar(onReveal = { inputRevealed = true })
            } else {
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    enabled = !saving,
                    placeholder = { Text("写下想法，或用语音输入") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 5,
                    shape = RoundedCornerShape(12.dp),
                )
            }
            FlowRow(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                RumiVoiceInput(visible = draftVisible, enabled = !saving && !processing) { text ->
                    if (!saving) {
                        content = listOf(content, text).filter(String::isNotBlank).joinToString("\n")
                        inputRevealed = true
                    }
                }
                if (draftVisible) {
                    TextButton(
                        enabled = !saving && !processing,
                        onClick = {
                            runCatching { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                                .onFailure { Toast.makeText(context, "无法打开照片选择器", Toast.LENGTH_SHORT).show() }
                        },
                    ) {
                        HajimiIcon(Icons.Rounded.Photo, null)
                        Text(if (processing) "读取中" else if (hasPhoto) "换照片" else "照片")
                    }
                    TextButton(onClick = { wellnessExpanded = !wellnessExpanded }) {
                        Text(if (wellnessExpanded) "收起身体记录" else "身体记录")
                    }
                }
            }
            if (draftVisible && hasPhoto) {
                NotePhoto(repository, editingUuid, image)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("照片仅存本机，备份时包含", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                    TextButton(enabled = !saving, onClick = { image = null; removedPhoto = true }) { Text("移除") }
                }
            }
            if (draftVisible) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MAJULA_TAGS.forEach { tag ->
                        FilterChip(
                            selected = selectedTag == tag,
                            onClick = { selectedTag = tag },
                            label = { Text(tag, style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }
                MajulaScaleRow(label = "心情", value = moodScore, onChange = { moodScore = it })
                MajulaScaleRow(label = "精力", value = energyScore, onChange = { energyScore = it })
                if (wellnessExpanded) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("睡眠", "饮食", "运动", "服药").forEach { label ->
                            TextButton(onClick = {
                                selectedTag = "身体"
                                if (content.isBlank()) content = label
                                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                                wellnessNote = listOf(wellnessNote, "$time $label").filter { it.isNotBlank() }.joinToString("\n")
                            }) { Text(label) }
                        }
                    }
                    OutlinedTextField(
                        value = wellnessNote,
                        onValueChange = { wellnessNote = it },
                        placeholder = { Text("点上方分类记下时间，可再补充感受") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 1,
                        maxLines = 3,
                        shape = RoundedCornerShape(12.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (editingUuid != null && draftVisible) {
                    TextButton(onClick = ::resetEditor) { Text("取消") }
                    Spacer(modifier = Modifier.width(4.dp))
                }
                FilledTonalButton(
                    onClick = ::submit,
                    enabled = (content.isNotBlank() || hasPhoto) && !saving && !processing &&
                        (!privacyShieldEnabled || inputRevealed),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    HajimiIcon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(if (editingUuid == null) "记录此刻" else "保存修改")
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            // --- 温柔复盘曲线 ---
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "温柔复盘",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = trendDays == 7,
                        onClick = { trendDays = 7 },
                        label = { Text("7 天", style = MaterialTheme.typography.labelMedium) },
                    )
                    FilterChip(
                        selected = trendDays == 30,
                        onClick = { trendDays = 30 },
                        label = { Text("30 天", style = MaterialTheme.typography.labelMedium) },
                    )
                }
            }

            Text(
                text = gentleSummary.trendLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (gentleSummary.points.isNotEmpty()) {
                MajulaGentleTrendCanvas(summary = gentleSummary)
                MajulaTrendDateAxis(summary = gentleSummary)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MajulaLegendDot(color = MaterialTheme.colorScheme.primary, label = "心情")
                    MajulaLegendDot(color = MaterialTheme.colorScheme.tertiary, label = "精力")
                    Text(
                        text = "空白的日子也算好好生活",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            RumiCalendar(
                entries = allEntries, today = today, selected = day,
                onSelected = { day = it; history = false },
                anniversaries = anniversaries, showHistory = history,
                onHistory = { history = it; day = null },
                masked = privacyShieldEnabled && !inputRevealed,
            )

            // --- 搜索与时间线回看 ---
            Text(
                text = "时间线回看",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索标题、正文、标签或备注") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = tagFilter == null,
                    onClick = { tagFilter = null },
                    label = { Text("全部", style = MaterialTheme.typography.labelMedium) },
                )
                MAJULA_TAGS.forEach { tag ->
                    FilterChip(
                        selected = tagFilter == tag,
                        onClick = { tagFilter = if (tagFilter == tag) null else tag },
                        label = { Text(tag, style = MaterialTheme.typography.labelMedium) },
                    )
                }
            }

            if (visibleEntries.isEmpty()) {
                Text(
                    text = if (allEntries.isEmpty()) "还没有速记" else "没有符合条件的速记",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            } else {
                Text(
                    text = "${visibleEntries.size} 条速记",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                visibleEntries.take(pageSize).forEach { entry ->
                    MajulaTimelineEntry(
                        entry = entry,
                        repository = repository,
                        hasPhoto = entry.uuid in photos,
                        privacyShieldEnabled = privacyShieldEnabled,
                        revealed = revealedUuid == entry.uuid,
                        onToggleReveal = {
                            revealedUuid = if (revealedUuid == entry.uuid) null else entry.uuid
                        },
                        onEdit = { beginEdit(entry) },
                        onDelete = { toDelete = entry.uuid },
                    )
                }
                if (visibleEntries.size > pageSize) {
                    TextButton(onClick = { pageSize += 10 }) { Text("查看更多") }
                }
            }
        }
    }
}

@Composable
private fun PrivacyMaskedBar(onReveal: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onReveal),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HajimiIcon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "隐私护盾已收起，点按临时查看",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MajulaScaleRow(
    label: String,
    value: Int,
    onChange: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(32.dp),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            (1..5).forEach { score ->
                FilterChip(
                    selected = value == score,
                    onClick = { onChange(if (value == score) 0 else score) },
                    label = { Text("$score", style = MaterialTheme.typography.labelMedium) },
                )
            }
        }
    }
}

@Composable
private fun MajulaGentleTrendCanvas(summary: RoutineChartMath.GentleTrendSummary) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val moodColor = MaterialTheme.colorScheme.primary
    val energyColor = MaterialTheme.colorScheme.tertiary
    val points = summary.points

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(110.dp),
    ) {
        if (points.isEmpty()) return@Canvas
        val left = 4.dp.toPx()
        val right = size.width - 4.dp.toPx()
        val top = 8.dp.toPx()
        val bottom = 8.dp.toPx()
        val usableW = (right - left).coerceAtLeast(1f)
        val usableH = (size.height - top - bottom).coerceAtLeast(1f)

        fun xOf(index: Int): Float =
            if (points.size <= 1) left + usableW / 2f
            else left + usableW * index.toFloat() / (points.size - 1).toFloat()

        fun yOf(score: Float): Float =
            top + usableH * (1f - (score / 5f).coerceIn(0f, 1f))

        listOf(1f, 3f, 5f).forEach { level ->
            drawLine(
                color = gridColor,
                start = Offset(left, yOf(level)),
                end = Offset(right, yOf(level)),
                strokeWidth = 1.dp.toPx(),
            )
        }

        fun drawSeries(values: List<Float?>, color: Color) {
            var i = 0
            while (i < values.size) {
                if (values[i] == null) {
                    i += 1
                    continue
                }
                val run = ArrayList<Pair<Int, Float>>()
                while (i < values.size && values[i] != null) {
                    run.add(i to values[i]!!)
                    i += 1
                }
                if (run.size >= 2) {
                    val coords = run.map { Offset(xOf(it.first), yOf(it.second)) }
                    val offsets = RoutineChartMath.bezierControlOffsets(coords.map { it.y })
                    val path = Path()
                    path.moveTo(coords.first().x, coords.first().y)
                    for (k in 0 until coords.size - 1) {
                        val dx = (coords[k + 1].x - coords[k].x) / 3f
                        val (c1, c2) = offsets[k]
                        path.cubicTo(
                            coords[k].x + dx,
                            coords[k].y + c1,
                            coords[k + 1].x - dx,
                            coords[k + 1].y + c2,
                            coords[k + 1].x,
                            coords[k + 1].y,
                        )
                    }
                    drawPath(
                        path = path,
                        color = color,
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
                run.forEach { (index, score) ->
                    drawCircle(
                        color = color,
                        radius = 2.4.dp.toPx(),
                        center = Offset(xOf(index), yOf(score)),
                    )
                }
            }
        }

        drawSeries(points.map { it.moodAvg }, moodColor)
        drawSeries(points.map { it.energyAvg }, energyColor)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MajulaTrendDateAxis(summary: RoutineChartMath.GentleTrendSummary) {
    val points = summary.points
    if (points.isEmpty()) return
    val ticks = if (points.size <= 7) {
        points.indices.toList()
    } else {
        RoutineChartMath.axisTickIndexes(points.size, maxTicks = 5)
    }
    Row(modifier = Modifier.fillMaxWidth()) {
        points.forEachIndexed { index, point ->
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                if (index in ticks) {
                    Text(
                        text = point.dateLabel,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MajulaLegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MajulaTimelineEntry(
    entry: MajulaEntryEntity,
    repository: RumiRepository,
    hasPhoto: Boolean,
    privacyShieldEnabled: Boolean,
    revealed: Boolean,
    onToggleReveal: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val masked = privacyShieldEnabled && !revealed
    var photoExpanded by remember(entry.uuid, entry.updatedAtMillis, masked) { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = majulaTimeLabel(entry.updatedAtMillis),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    IconButton(onClick = onEdit) {
                        HajimiIcon(
                            imageVector = Icons.Rounded.EditNote,
                            contentDescription = "编辑",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    IconButton(onClick = onDelete) {
                        HajimiIcon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "删除速记",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            if (!masked) {
                Text(
                    buildList {
                        add(entry.tag.ifBlank { MAJULA_TAGS.first() })
                        if (entry.moodScore in 1..5) add("心情 ${entry.moodScore}")
                        if (entry.energyScore in 1..5) add("精力 ${entry.energyScore}")
                    }.joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (!masked && entry.title.isNotBlank() && entry.title != entry.content.take(24)) {
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (masked) {
                PrivacyMaskedBar(onReveal = onToggleReveal)
            } else {
                Text(
                    text = entry.content,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (hasPhoto) {
                    TextButton(onClick = { photoExpanded = !photoExpanded }) {
                        Text(if (photoExpanded) "收起照片" else "查看本机照片")
                    }
                    if (photoExpanded) NotePhoto(repository, entry.uuid)
                }
                if (entry.wellnessNote.isNotBlank()) {
                    Text(
                        text = entry.wellnessNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (privacyShieldEnabled) {
                    TextButton(onClick = onToggleReveal) {
                        HajimiIcon(
                            imageVector = Icons.Rounded.LockOpen,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("收起", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

private fun majulaTimeLabel(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
