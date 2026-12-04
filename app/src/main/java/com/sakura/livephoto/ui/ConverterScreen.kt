package com.sakura.livephoto.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.sakura.livephoto.core.ConversionStage
import com.sakura.livephoto.ui.theme.LivePhotoConverterTheme
import java.text.DecimalFormat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConverterScreen(
    state: UiState,
    logs: List<ConversionLogLine>,
    onPickFile: () -> Unit,
    onScanGallery: () -> Unit,
    onConvert: () -> Unit,
    onDeleteToggle: (Boolean) -> Unit,
    onClearLogs: () -> Unit,
    onCancelScan: () -> Unit,
    onConfirmScan: () -> Unit,
    onCancelScanConfirmation: () -> Unit,
    onScanDuplicates: () -> Unit,
    onCancelDuplicateScan: () -> Unit,
    onConfirmDuplicateCleanup: () -> Unit,
    onCancelDuplicateConfirmation: () -> Unit
) {
    val busy = state.isBusy

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Live 转换器") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FileSummary(state)
                StatusSummary(state)
                ActionButtons(
                    state = state,
                    busy = busy,
                    onPickFile = onPickFile,
                    onScanGallery = onScanGallery,
                    onScanDuplicates = onScanDuplicates,
                    onConvert = onConvert
                )
                DeleteOption(
                    checked = state.deleteSourceAfterSave,
                    enabled = !busy,
                    onCheckedChange = onDeleteToggle
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LogSection(
                    logs = logs,
                    onClearLogs = onClearLogs
                )
            }
        }
    }

    if (state.phase == UiPhase.SCANNING) {
        FullScreenProgress(
            title = "扫描相册",
            current = state.scanProgress?.scanned ?: 0,
            total = state.scanProgress?.total ?: 0,
            onCancel = onCancelScan
        )
    }
    if (state.phase == UiPhase.SCANNING_DUPLICATES) {
        FullScreenProgress(
            title = "扫描重复照片",
            current = state.duplicateScanProgress?.scanned ?: 0,
            total = state.duplicateScanProgress?.total ?: 0,
            onCancel = onCancelDuplicateScan
        )
    }
    if (state.phase == UiPhase.CONVERTING) {
        FullScreenProgress(
            title = "正在转换",
            current = (state.currentIndex + 1).coerceAtMost(state.selectedCount),
            total = state.selectedCount,
            fraction = conversionProgress(state)
        )
    }
    if (state.phase == UiPhase.SCAN_CONFIRMING) {
        ScanConfirmationDialog(
            count = state.scannedCandidates.size,
            onDismissRequest = onCancelScanConfirmation,
            onConfirm = onConfirmScan
        )
    }
    if (state.phase == UiPhase.DUPLICATE_CONFIRMING) {
        DuplicateCleanupDialog(
            groupCount = state.duplicateGroupCount,
            photoCount = state.duplicatePhotoCount,
            deleteCount = state.duplicateToDeleteCount,
            onDismissRequest = onCancelDuplicateConfirmation,
            onConfirm = onConfirmDuplicateCleanup
        )
    }
    if (state.phase == UiPhase.DELETING_DUPLICATES) {
        FullScreenProgress(
            title = "清理重复照片",
            current = state.duplicateDeletedCount + state.duplicateFailedCount,
            total = state.duplicateToDeleteCount
        )
    }
}

@Composable
private fun FileSummary(state: UiState) {
    val isScanConfirmation = state.phase == UiPhase.SCAN_CONFIRMING
    val isDuplicateWorkflow = state.phase in setOf(
        UiPhase.SCANNING_DUPLICATES,
        UiPhase.DUPLICATE_CONFIRMING,
        UiPhase.DELETING_DUPLICATES,
        UiPhase.DUPLICATES_DONE
    )
    val count = when {
        isScanConfirmation -> state.scannedCandidates.size
        isDuplicateWorkflow -> state.duplicateToDeleteCount
        else -> state.selectedCount
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier.size(52.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = if (count <= 1) "JPG" else count.toString(),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val single = if (isScanConfirmation) null else state.items.singleOrNull()
                Text(
                    text = when {
                        isScanConfirmation -> "$count 张图片"
                        state.phase == UiPhase.SCANNING_DUPLICATES -> "扫描重复中"
                        state.phase == UiPhase.DUPLICATE_CONFIRMING ->
                            "${state.duplicateGroupCount} 组重复照片"
                        state.phase == UiPhase.DELETING_DUPLICATES ->
                            "正在清理重复项"
                        state.phase == UiPhase.DUPLICATES_DONE -> "重复项已清理"
                        single != null -> single.fileName
                        state.phase == UiPhase.SCANNING -> "扫描中"
                        count > 1 -> "$count 张图片"
                        else -> "未选择图片"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        single != null -> formatBytes(single.fileSize)
                        isScanConfirmation -> "待确认"
                        state.phase == UiPhase.SCANNING -> ""
                        state.phase == UiPhase.SCANNING_DUPLICATES -> "正在读取照片索引"
                        state.phase == UiPhase.DUPLICATE_CONFIRMING ->
                            "可清理 $count 张"
                        state.phase == UiPhase.DELETING_DUPLICATES ->
                            "${state.duplicateDeletedCount} / ${state.duplicateToDeleteCount}"
                        state.phase == UiPhase.DUPLICATES_DONE ->
                            "删除 ${state.duplicateDeletedCount}，失败 ${state.duplicateFailedCount}"
                        count > 1 ->
                            "${state.completedCount} / $count 已完成"
                        else -> "选择图库中的 JPG"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatusSummary(state: UiState) {
    val transientError = state.errorMessage != null &&
        state.phase !in setOf(
            UiPhase.FAILED,
            UiPhase.SUCCESS,
            UiPhase.CANCELLED,
            UiPhase.DUPLICATES_DONE
        )
    val error = transientError || state.phase == UiPhase.FAILED
    val text = if (transientError) {
        state.errorMessage.orEmpty()
    } else {
        when (state.phase) {
            UiPhase.IDLE -> "未选择图片"
            UiPhase.ANALYZING -> "读取中"
            UiPhase.READY -> "${state.selectedCount} 张待转换"
            UiPhase.SCANNING -> "扫描中"
            UiPhase.SCAN_CONFIRMING -> "待确认"
            UiPhase.SCANNING_DUPLICATES -> "扫描重复中"
            UiPhase.DUPLICATE_CONFIRMING ->
                "发现 ${state.duplicateGroupCount} 组，待确认"
            UiPhase.DELETING_DUPLICATES ->
                "已清理 ${state.duplicateDeletedCount} / ${state.duplicateToDeleteCount}"
            UiPhase.DUPLICATES_DONE ->
                "删除 ${state.duplicateDeletedCount}，失败 ${state.duplicateFailedCount}"
            UiPhase.CONVERTING ->
                "${state.currentIndex + 1} / ${state.selectedCount}"
            UiPhase.AWAITING_DELETE -> state.pendingDeletion?.let {
                "等待删除确认：第 ${it.batchNumber}/${it.totalBatches} 批"
            } ?: "等待删除确认"
            UiPhase.SUCCESS ->
                "成功 ${state.savedCount}，跳过 ${state.skippedCount}，失败 ${state.failedCount}"
            UiPhase.CANCELLED -> state.errorMessage ?: "已取消"
            UiPhase.FAILED -> state.errorMessage ?: "转换失败"
        }
    }
    val active = state.phase in setOf(
        UiPhase.ANALYZING,
        UiPhase.SCANNING,
        UiPhase.SCANNING_DUPLICATES,
        UiPhase.DELETING_DUPLICATES,
        UiPhase.CONVERTING,
        UiPhase.AWAITING_DELETE
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (active) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp
            )
        } else {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        if (error) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        MaterialTheme.shapes.small
                    )
            )
        }
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = if (error) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ActionButtons(
    state: UiState,
    busy: Boolean,
    onPickFile: () -> Unit,
    onScanGallery: () -> Unit,
    onScanDuplicates: () -> Unit,
    onConvert: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        OutlinedButton(
            onClick = onPickFile,
            enabled = !busy,
            modifier = Modifier
                .weight(1f)
                .height(52.dp)
        ) {
            Text(if (state.items.isEmpty()) "选择" else "重选")
        }
        Button(
            onClick = onConvert,
            enabled = state.phase == UiPhase.READY,
            modifier = Modifier
                .weight(1f)
                .height(52.dp)
        ) {
            Text(if (state.phase == UiPhase.CONVERTING) "转换中" else "转换")
        }
    }
    FilledTonalButton(
        onClick = onScanGallery,
        enabled = !busy,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Text("扫描相册")
    }
    OutlinedButton(
        onClick = onScanDuplicates,
        enabled = !busy,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Text("扫描并清理相册重复项")
    }
}

@Composable
private fun DeleteOption(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        ListItem(
            headlineContent = { Text("完成后删除源文件") },
            supportingContent = {
                Text(if (checked) "需要系统确认" else "保留源文件")
            },
            trailingContent = {
                Switch(
                    checked = checked,
                    onCheckedChange = onCheckedChange,
                    enabled = enabled
                )
            }
        )
    }
}

@Composable
private fun LogSection(logs: List<ConversionLogLine>, onClearLogs: () -> Unit) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val text = remember(logs) {
        logs.joinToString("\n", transform = ConversionLogLine::formatted)
    }
    LaunchedEffect(logs.lastOrNull()?.sequence) {
        if (logs.isNotEmpty()) scrollState.animateScrollTo(scrollState.maxValue)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "日志",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium
        )
        TextButton(
            onClick = {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("Live Photo 日志", text))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            },
            enabled = text.isNotEmpty()
        ) {
            Text("复制")
        }
        TextButton(
            onClick = onClearLogs,
            enabled = logs.isNotEmpty()
        ) {
            Text("清空")
        }
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .height(130.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        SelectionContainer {
            Text(
                text = text.ifBlank { "暂无日志" },
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(12.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ScanConfirmationDialog(
    count: Int,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit
) {
    Dialog(onDismissRequest = onDismissRequest) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 360.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "转换 $count 张图片？",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    text = "转换结果将保存到相册。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismissRequest) {
                        Text("取消")
                    }
                    TextButton(onClick = onConfirm) {
                        Text("转换")
                    }
                }
            }
        }
    }
}

@Composable
private fun DuplicateCleanupDialog(
    groupCount: Int,
    photoCount: Int,
    deleteCount: Int,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit
) {
    Dialog(onDismissRequest = onDismissRequest) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 360.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "清理 $deleteCount 张重复照片？",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    text = "发现 $groupCount 组、共 $photoCount 张重复照片。" +
                        "每组保留最早的一张，其余分批请求系统删除。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismissRequest) {
                        Text("取消")
                    }
                    TextButton(onClick = onConfirm) {
                        Text("清理")
                    }
                }
            }
        }
    }
}

@Composable
private fun FullScreenProgress(
    title: String,
    current: Int,
    total: Int,
    fraction: Float? = null,
    onCancel: (() -> Unit)? = null
) {
    val progress = fraction ?: if (total > 0) {
        current.toFloat() / total
    } else {
        0f
    }
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.56f))
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 340.dp),
                shape = MaterialTheme.shapes.large,
                tonalElevation = 6.dp,
                shadowElevation = 12.dp
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Text(
                        "${(progress * 100).toInt().coerceIn(0, 100)}%",
                        style = MaterialTheme.typography.headlineLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                    )
                    Text(
                        "$current / $total",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (onCancel != null) {
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Text("取消")
                        }
                    }
                }
            }
        }
    }
}

private fun conversionProgress(state: UiState): Float {
    if (state.selectedCount <= 0) return 0f
    val finished = state.items.count {
        it.status == BatchItemStatus.SAVED || it.status == BatchItemStatus.FAILED
    }
    val stageProgress = when (state.stage) {
        ConversionStage.ANALYZING -> 0.08f
        ConversionStage.REWRITING_METADATA -> 0.3f
        ConversionStage.VALIDATING_STRUCTURE -> 0.68f
        ConversionStage.SAVING_TO_GALLERY -> 0.84f
        ConversionStage.VERIFYING_COPY -> 0.96f
        null -> 0.02f
    }
    return ((finished + stageProgress) / state.selectedCount).coerceIn(0f, 1f)
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 0) return ""
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "${DecimalFormat("0.0").format(kb)} KB"
    return "${DecimalFormat("0.0").format(kb / 1024.0)} MB"
}

@Preview(showBackground = true, widthDp = 390, heightDp = 760)
@Composable
private fun ConverterScreenPreview() {
    LivePhotoConverterTheme(darkTheme = false, dynamicColor = false) {
        ConverterScreen(
            state = UiState(),
            logs = emptyList(),
            onPickFile = {},
            onScanGallery = {},
            onConvert = {},
            onDeleteToggle = {},
            onClearLogs = {},
            onCancelScan = {},
            onConfirmScan = {},
            onCancelScanConfirmation = {},
            onScanDuplicates = {},
            onCancelDuplicateScan = {},
            onConfirmDuplicateCleanup = {},
            onCancelDuplicateConfirmation = {}
        )
    }
}
