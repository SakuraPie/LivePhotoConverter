package com.sakura.livephoto.ui

import android.app.Application
import android.content.ContentUris
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.sakura.livephoto.core.ConversionStage
import com.sakura.livephoto.core.CaptureTimeParser
import com.sakura.livephoto.core.InspectedSource
import com.sakura.livephoto.core.LivePhotoAnalyzer
import com.sakura.livephoto.core.LivePhotoConverter
import com.sakura.livephoto.core.LivePhotoException
import com.sakura.livephoto.core.LivePhotoOutputTarget
import com.sakura.livephoto.core.LivePhotoTargetResolver
import com.sakura.livephoto.core.nativeInputLayout
import com.sakura.livephoto.storage.MediaProbe
import com.sakura.livephoto.storage.MediaStoreSaver
import com.sakura.livephoto.storage.DuplicatePhotoScanner
import com.sakura.livephoto.storage.SavedMedia
import com.sakura.livephoto.storage.VideoInfo
import com.sakura.livephoto.storage.GalleryScanner
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class UiPhase {
    IDLE,
    ANALYZING,
    READY,
    SCANNING,
    SCAN_CONFIRMING,
    SCANNING_DUPLICATES,
    DUPLICATE_CONFIRMING,
    DELETING_DUPLICATES,
    DUPLICATES_DONE,
    CONVERTING,
    AWAITING_DELETE,
    SUCCESS,
    CANCELLED,
    FAILED
}

enum class BatchItemStatus {
    QUEUED,
    SAVED,
    SKIPPED,
    CANCELLED,
    FAILED
}

data class BatchItemUi(
    val id: String,
    val uri: Uri,
    val fileName: String,
    val fileSize: Long,
    val outputName: String,
    val status: BatchItemStatus = BatchItemStatus.QUEUED,
    val outputUri: Uri? = null,
    val savedName: String? = null,
    val savedSize: Long = -1,
    val deletionRequested: Boolean = false,
    val sourceDeleted: Boolean = false
)

data class PendingDeletionTarget(
    val itemId: String,
    val sourceUri: Uri,
    val sourceName: String,
    val mediaUri: Uri?
)

data class PendingBatchDeletion(
    val id: Long,
    val targets: List<PendingDeletionTarget>,
    val launched: Boolean = false,
    val batchNumber: Int = 1,
    val totalBatches: Int = 1
)

data class ScanProgressUi(
    val scanned: Int,
    val total: Int
)

data class UiState(
    val phase: UiPhase = UiPhase.IDLE,
    val items: List<BatchItemUi> = emptyList(),
    val currentIndex: Int = 0,
    val deleteSourceAfterSave: Boolean = true,
    val stage: ConversionStage? = null,
    val errorMessage: String? = null,
    val pendingDeletion: PendingBatchDeletion? = null,
    val scanProgress: ScanProgressUi? = null,
    val scannedCandidates: List<BatchItemUi> = emptyList(),
    val duplicateScanProgress: ScanProgressUi? = null,
    val duplicateGroupCount: Int = 0,
    val duplicatePhotoCount: Int = 0,
    val duplicateToDeleteCount: Int = 0,
    val duplicateDeletedCount: Int = 0,
    val duplicateFailedCount: Int = 0
) {
    val selectedCount: Int get() = items.size
    val savedCount: Int get() = items.count { it.status == BatchItemStatus.SAVED }
    val skippedCount: Int get() = items.count { it.status == BatchItemStatus.SKIPPED }
    val cancelledCount: Int get() = items.count { it.status == BatchItemStatus.CANCELLED }
    val failedCount: Int get() = items.count { it.status == BatchItemStatus.FAILED }
    val completedCount: Int get() = savedCount + skippedCount + cancelledCount + failedCount
    val isBusy: Boolean
        get() = phase in setOf(
            UiPhase.ANALYZING,
            UiPhase.SCANNING,
            UiPhase.SCAN_CONFIRMING,
            UiPhase.SCANNING_DUPLICATES,
            UiPhase.DUPLICATE_CONFIRMING,
            UiPhase.DELETING_DUPLICATES,
            UiPhase.CONVERTING,
            UiPhase.AWAITING_DELETE
        )
}

private data class PreparedSource(
    val uri: Uri,
    val fileName: String,
    val fileSize: Long,
    val inspection: InspectedSource,
    val videoInfo: VideoInfo,
    val outputName: String,
    val taskDirectory: File,
    val sourceFile: File,
    val captureTime: Long?,
    val originalModifiedAt: Long?,
    val originalTakenAt: Long?
)

private data class OriginalTimes(
    val modifiedAt: Long?,
    val takenAt: Long?
)

class ConversionViewModel(
    private val application: Application
) : ViewModel() {
    companion object {
        private const val WORK_CHUNK_SIZE = 1000
    }

    class Factory(
        private val application: Application
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (!modelClass.isAssignableFrom(ConversionViewModel::class.java)) {
                throw IllegalArgumentException("Unknown ViewModel: ${modelClass.name}")
            }
            @Suppress("UNCHECKED_CAST")
            return ConversionViewModel(application) as T
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val logStore = ConversionLogStore()
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()
    val logs: StateFlow<List<ConversionLogLine>> = logStore.lines
    private var deletionRequestId = 0L
    private var deletionCompletion: CompletableDeferred<Boolean>? = null
    private var conversionJob: Job? = null
    private var scanToken = 0L
    private var itemsBeforeScan: List<BatchItemUi> = emptyList()
    private var duplicateScanToken = 0L
    private var duplicateItemsBeforeScan: List<BatchItemUi> = emptyList()
    private var duplicateDeletionQueue: List<PendingDeletionTarget> = emptyList()
    private val outputTarget = LivePhotoTargetResolver.fromManufacturer(Build.MANUFACTURER)

    init {
        logStore.info("应用启动，日志容量 1000 行")
        logStore.info("默认设置：批量转换成功后请求删除源文件")
        logStore.info(
            "设备品牌=${Build.MANUFACTURER}，自动输出目标=$outputTarget"
        )
        scope.launch(Dispatchers.IO) { cleanupOldTasks() }
    }

    fun recordUiEvent(level: LogLevel, message: String) {
        logStore.add(level, message)
    }

    fun clearLogs() {
        logStore.clear()
    }

    fun selectSources(uris: List<Uri>, writePermissionGranted: Boolean) {
        if (_state.value.isBusy || uris.isEmpty()) return
        val deleteSetting = _state.value.deleteSourceAfterSave
        _state.value = UiState(
            phase = UiPhase.ANALYZING,
            deleteSourceAfterSave = deleteSetting
        )
        logStore.info(
            "收到图库选择：${uris.size} 个 URI，写入授权=$writePermissionGranted；" +
                "将按单文件串行处理"
        )

        scope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.distinctBy(Uri::toString).mapIndexed { index, uri ->
                    val (name, size) = queryDisplayInfo(uri)
                    BatchItemUi(
                        id = "${System.nanoTime()}-$index",
                        uri = uri,
                        fileName = name,
                        fileSize = size,
                        outputName = LivePhotoConverter.suggestedOutputName(name)
                    )
                }
            }
            _state.value = _state.value.copy(
                phase = if (items.isEmpty()) UiPhase.IDLE else UiPhase.READY,
                items = items
            )
            items.forEachIndexed { index, item ->
                logStore.info(
                    "待转换 ${index + 1}/${items.size}：${item.fileName}，" +
                        "${item.fileSize} 字节，输出=${item.outputName}"
                )
            }
        }
    }

    fun scanAllGallery() {
        if (_state.value.isBusy) return
        val token = ++scanToken
        itemsBeforeScan = _state.value.items
        val previousPhase = if (itemsBeforeScan.isEmpty()) UiPhase.IDLE else UiPhase.READY
        val deleteSetting = _state.value.deleteSourceAfterSave
        _state.value = _state.value.copy(
            phase = UiPhase.SCANNING,
            items = emptyList(),
            errorMessage = null,
            scanProgress = ScanProgressUi(scanned = 0, total = 0),
            scannedCandidates = emptyList(),
            deleteSourceAfterSave = deleteSetting
        )
        logStore.info("开始扫描全相册 JPEG 动态照片特征")

        scope.launch {
            try {
                var lastUiUpdate = 0L
                var lastLogUpdate = 0L
                val result = withContext(Dispatchers.IO) {
                    GalleryScanner.scan(
                        context = application,
                        skipLayout = outputTarget.nativeInputLayout,
                        onProgress = { progress ->
                            val now = System.nanoTime()
                            if (progress.scanned == progress.total ||
                                now - lastUiUpdate >= 80_000_000L
                            ) {
                                lastUiUpdate = now
                                if (token == scanToken) {
                                    _state.value = _state.value.copy(
                                        scanProgress = ScanProgressUi(
                                            progress.scanned,
                                            progress.total
                                        )
                                    )
                                }
                            }
                            if (progress.scanned == progress.total ||
                                now - lastLogUpdate >= 1_000_000_000L
                            ) {
                                lastLogUpdate = now
                                logStore.info(
                                    "扫描进度：${progress.scanned}/${progress.total}"
                                )
                            }
                        },
                        isCancelled = { token != scanToken }
                    )
                }
                if (token != scanToken) return@launch
                val candidates = result.candidates.mapIndexed { index, candidate ->
                    BatchItemUi(
                        id = "scan-${System.nanoTime()}-$index",
                        uri = candidate.uri,
                        fileName = candidate.fileName,
                        fileSize = candidate.fileSize,
                        outputName = LivePhotoConverter.suggestedOutputName(candidate.fileName)
                    )
                }
                if (candidates.isEmpty()) {
                    _state.value = _state.value.copy(
                        phase = previousPhase,
                        items = itemsBeforeScan,
                        scanProgress = null,
                        scannedCandidates = emptyList(),
                        errorMessage = "扫描完成：已扫描 ${result.scanned} 张，未发现可转换图片"
                    )
                    logStore.warn(
                        "扫描完成：${result.scanned} 张，未发现可转换图片，" +
                            "跳过本机原生 ${result.skippedNative} 张"
                    )
                } else {
                    _state.value = _state.value.copy(
                        phase = UiPhase.SCAN_CONFIRMING,
                        scanProgress = ScanProgressUi(result.scanned, result.scanned),
                        scannedCandidates = candidates,
                        errorMessage = null
                    )
                    logStore.success(
                        "扫描完成：${result.scanned} 张，发现 ${candidates.size} 张可转换，" +
                            "跳过本机原生 ${result.skippedNative} 张，读取异常 ${result.errors} 张"
                    )
                }
            } catch (error: Throwable) {
                if (token != scanToken) return@launch
                logError("扫描全相册失败", error)
                _state.value = _state.value.copy(
                    phase = previousPhase,
                    items = itemsBeforeScan,
                    scanProgress = null,
                    scannedCandidates = emptyList(),
                    errorMessage = "扫描失败：${error.userText()}"
                )
            }
        }
    }

    fun onScanPermissionDenied() {
        logStore.warn("未获得照片读取权限，无法扫描全相册")
        _state.value = _state.value.copy(
            errorMessage = "扫描全相册需要照片读取权限"
        )
    }

    fun cancelScan() {
        if (_state.value.phase != UiPhase.SCANNING) return
        scanToken++
        logStore.info("用户取消全相册扫描")
        _state.value = _state.value.copy(
            phase = if (itemsBeforeScan.isEmpty()) UiPhase.IDLE else UiPhase.READY,
            items = itemsBeforeScan,
            scanProgress = null,
            scannedCandidates = emptyList()
        )
    }

    fun confirmScanAndConvert() {
        val candidates = _state.value.scannedCandidates
        if (_state.value.phase != UiPhase.SCAN_CONFIRMING || candidates.isEmpty()) return
        logStore.info("确认转换扫描到的 ${candidates.size} 张图片")
        _state.value = _state.value.copy(
            phase = UiPhase.READY,
            items = candidates,
            scannedCandidates = emptyList(),
            scanProgress = null,
            errorMessage = null
        )
        itemsBeforeScan = emptyList()
        convert()
    }

    fun cancelScanConfirmation() {
        if (_state.value.phase != UiPhase.SCAN_CONFIRMING) return
        logStore.info("用户取消转换扫描结果")
        _state.value = _state.value.copy(
            phase = if (itemsBeforeScan.isEmpty()) UiPhase.IDLE else UiPhase.READY,
            items = itemsBeforeScan,
            scannedCandidates = emptyList(),
            scanProgress = null
        )
        itemsBeforeScan = emptyList()
    }

    fun scanDuplicatePhotos() {
        if (_state.value.isBusy) return
        val token = ++duplicateScanToken
        duplicateItemsBeforeScan = _state.value.items
        val previousPhase = if (duplicateItemsBeforeScan.isEmpty()) {
            UiPhase.IDLE
        } else {
            UiPhase.READY
        }
        val deleteSetting = _state.value.deleteSourceAfterSave
        _state.value = _state.value.copy(
            phase = UiPhase.SCANNING_DUPLICATES,
            items = emptyList(),
            errorMessage = null,
            pendingDeletion = null,
            duplicateScanProgress = ScanProgressUi(0, 0),
            duplicateGroupCount = 0,
            duplicatePhotoCount = 0,
            duplicateToDeleteCount = 0,
            duplicateDeletedCount = 0,
            duplicateFailedCount = 0,
            deleteSourceAfterSave = deleteSetting
        )
        duplicateDeletionQueue = emptyList()
        logStore.info("开始扫描相册重复照片")

        scope.launch {
            try {
                var lastUiUpdate = 0L
                var lastLogUpdate = 0L
                val result = withContext(Dispatchers.IO) {
                    DuplicatePhotoScanner.scan(
                        context = application,
                        onProgress = { progress ->
                            val now = System.nanoTime()
                            if (progress.processed == progress.total ||
                                now - lastUiUpdate >= 80_000_000L
                            ) {
                                lastUiUpdate = now
                                if (token == duplicateScanToken) {
                                    _state.value = _state.value.copy(
                                        duplicateScanProgress = ScanProgressUi(
                                            progress.processed,
                                            progress.total
                                        )
                                    )
                                }
                            }
                            if (progress.processed == progress.total ||
                                now - lastLogUpdate >= 1_000_000_000L
                            ) {
                                lastLogUpdate = now
                                logStore.info(
                                    "重复扫描进度：${progress.processed}/${progress.total}"
                                )
                            }
                        },
                        isCancelled = { token != duplicateScanToken }
                    )
                }
                if (token != duplicateScanToken) return@launch

                val deletionTargets = result.duplicatesToDelete.map { photo ->
                    PendingDeletionTarget(
                        itemId = "duplicate-${photo.entry.mediaId}",
                        sourceUri = photo.uri,
                        sourceName = photo.entry.displayName,
                        mediaUri = photo.uri
                    )
                }
                duplicateDeletionQueue = deletionTargets
                val duplicatePhotoCount = result.groups.sumOf { it.photos.size }
                when {
                    result.groups.isEmpty() -> {
                        _state.value = _state.value.copy(
                            phase = previousPhase,
                            items = duplicateItemsBeforeScan,
                            duplicateScanProgress = null,
                            errorMessage =
                                "扫描完成：${result.scannedPhotos} 张照片中未发现重复项"
                        )
                        logStore.success(
                            "重复扫描完成：${result.scannedPhotos} 张照片，未发现重复项，" +
                                "读取异常 ${result.hashErrors} 张"
                        )
                    }

                    else -> {
                        _state.value = _state.value.copy(
                            phase = UiPhase.DUPLICATE_CONFIRMING,
                            duplicateScanProgress = null,
                            duplicateGroupCount = result.groups.size,
                            duplicatePhotoCount = duplicatePhotoCount,
                            duplicateToDeleteCount = deletionTargets.size,
                            duplicateDeletedCount = 0,
                            duplicateFailedCount = 0,
                            errorMessage = null
                        )
                        logStore.success(
                            "重复扫描完成：${result.scannedPhotos} 张照片，" +
                                "发现 ${result.groups.size} 组、$duplicatePhotoCount 张重复照片，" +
                                "可清理 ${deletionTargets.size} 张，读取异常 ${result.hashErrors} 张"
                        )
                    }
                }
            } catch (error: Throwable) {
                if (token != duplicateScanToken) return@launch
                logError("扫描重复照片失败", error)
                _state.value = _state.value.copy(
                    phase = previousPhase,
                    items = duplicateItemsBeforeScan,
                    duplicateScanProgress = null,
                    errorMessage = "扫描重复照片失败：${error.userText()}"
                )
            }
        }
    }

    fun onDuplicateScanPermissionDenied() {
        logStore.warn("未获得照片读取权限，无法扫描重复照片")
        _state.value = _state.value.copy(
            errorMessage = "扫描重复照片需要照片读取权限"
        )
    }

    fun cancelDuplicateScan() {
        if (_state.value.phase != UiPhase.SCANNING_DUPLICATES) return
        duplicateScanToken++
        logStore.info("用户取消重复照片扫描")
        _state.value = _state.value.copy(
            phase = if (duplicateItemsBeforeScan.isEmpty()) {
                UiPhase.IDLE
            } else {
                UiPhase.READY
            },
            items = duplicateItemsBeforeScan,
            duplicateScanProgress = null,
            errorMessage = null
        )
    }

    fun confirmDuplicateCleanup() {
        if (_state.value.phase != UiPhase.DUPLICATE_CONFIRMING ||
            duplicateDeletionQueue.isEmpty()
        ) {
            return
        }
        logStore.info(
            "确认清理 ${duplicateDeletionQueue.size} 张重复照片，每组保留最早项"
        )
        _state.value = _state.value.copy(
            phase = UiPhase.DELETING_DUPLICATES,
            errorMessage = null
        )
        duplicateItemsBeforeScan = emptyList()
        requestNextDuplicateDeletionBatch()
    }

    fun cancelDuplicateCleanupConfirmation() {
        if (_state.value.phase != UiPhase.DUPLICATE_CONFIRMING) return
        duplicateDeletionQueue = emptyList()
        logStore.info("用户取消重复照片清理")
        _state.value = _state.value.copy(
            phase = if (duplicateItemsBeforeScan.isEmpty()) {
                UiPhase.IDLE
            } else {
                UiPhase.READY
            },
            items = duplicateItemsBeforeScan,
            duplicateGroupCount = 0,
            duplicatePhotoCount = 0,
            duplicateToDeleteCount = 0,
            duplicateDeletedCount = 0,
            duplicateFailedCount = 0,
            errorMessage = null
        )
        duplicateItemsBeforeScan = emptyList()
    }

    fun setDeleteSourceAfterSave(enabled: Boolean) {
        if (_state.value.isBusy) return
        _state.value = _state.value.copy(deleteSourceAfterSave = enabled)
        logStore.info(if (enabled) "已开启：转换成功后删除源文件" else "已关闭：保留源文件")
    }

    fun convert() {
        val snapshot = _state.value
        if (snapshot.phase != UiPhase.READY || snapshot.items.isEmpty()) return
        logStore.info(
            "开始批量转换：${snapshot.items.size} 张，删除源文件=${snapshot.deleteSourceAfterSave}"
        )
        _state.value = snapshot.copy(
            phase = UiPhase.CONVERTING,
            currentIndex = 0,
            stage = ConversionStage.ANALYZING,
            errorMessage = null
        )

        conversionJob = scope.launch {
            val plannedItems = snapshot.items
            val workChunks = plannedItems.withIndex().chunked(WORK_CHUNK_SIZE)
            val deleteAfterSave = snapshot.deleteSourceAfterSave
            var savedCount = 0

            for ((chunkIndex, chunkItems) in workChunks.withIndex()) {
                val deletionTargets = mutableListOf<PendingDeletionTarget>()
                for ((index, item) in chunkItems) {
                _state.value = _state.value.copy(
                    currentIndex = index,
                    stage = ConversionStage.ANALYZING
                )
                logStore.info("开始处理 ${index + 1}/${plannedItems.size}：${item.fileName}")

                var prepared: PreparedSource? = null
                var saved: SavedMedia? = null
                try {
                    prepared = withContext(Dispatchers.IO) {
                        prepareSource(item.uri, item.fileName)
                    }
                    logSourceDetails(prepared, index, plannedItems.size)

                    val current = prepared
                    if (current.inspection.inputLayout == outputTarget.nativeInputLayout) {
                        logStore.info(
                            "${item.fileName} / 已是 ${outputTarget} 原生动态照片，跳过"
                        )
                        _state.value = _state.value.copy(
                            items = updateItem(index) {
                                it.copy(status = BatchItemStatus.SKIPPED)
                            }
                        )
                        continue
                    }
                    val savedMedia = withContext(Dispatchers.IO) {
                        val output = File(current.taskDirectory, current.outputName)
                        val artifact = LivePhotoConverter.convert(
                            sourceFile = current.sourceFile,
                            outputFile = output,
                            outputName = current.outputName,
                            onStage = { stage ->
                                _state.value = _state.value.copy(
                                    stage = stage,
                                    currentIndex = index
                                )
                                logStore.info("${item.fileName} / 阶段：${stageLabel(stage)}")
                            },
                            onLog = { message -> logStore.debug("${item.fileName} / $message") },
                            sourceFrameRate = current.videoInfo.frameRate,
                            outputTarget = outputTarget
                        )

                        logStore.info("${item.fileName} / 校验输出图像结构")
                        val outputInspection = LivePhotoAnalyzer.analyze(
                            artifact.tempFile,
                            artifact.outputName
                        )
                        MediaProbe.validateImage(artifact.tempFile, outputInspection)
                        val outputVideo = File(current.taskDirectory, "output_video.mp4")
                        MediaProbe.extractVideo(artifact.tempFile, outputInspection, outputVideo)
                        val outputVideoInfo = MediaProbe.inspectVideo(outputVideo)
                        verifyVideoMatches(current.videoInfo, outputVideoInfo)
                        logStore.success(
                            "${item.fileName} / 输出媒体检查通过：${outputVideoInfo.videoMime}"
                        )

                        _state.value = _state.value.copy(
                            stage = ConversionStage.SAVING_TO_GALLERY,
                            currentIndex = index
                        )
                        val result = MediaStoreSaver.save(
                            context = application,
                            artifact = artifact,
                            captureTimeMillis = current.captureTime
                        )
                        saved = result
                        _state.value = _state.value.copy(stage = ConversionStage.VERIFYING_COPY)
                        if (result.sha256 != artifact.sha256 ||
                            (result.size >= 0 && result.size != artifact.fileSize)
                        ) {
                            MediaStoreSaver.delete(application, result.uri)
                            throw LivePhotoException(
                                "相册文件回读校验失败，源文件已保留。",
                                "MediaStore SHA-256 mismatch"
                            )
                        }
                        logStore.success(
                            "${item.fileName} / 相册回读通过：${result.displayName}，" +
                                "${result.size} 字节，拍摄=${formatTime(result.dateTaken)}，" +
                                "文件时间=${formatTime(result.backingFileModifiedAt)}"
                        )
                        current.captureTime?.let { expected ->
                            val modifiedMatches = result.dateModifiedSeconds?.let {
                                kotlin.math.abs(it * 1000L - expected) < 1000L
                            } == true
                            val fileMatches = result.backingFileModifiedAt?.let {
                                kotlin.math.abs(it - expected) < 1000L
                            } == true
                            if (!modifiedMatches || !fileMatches) {
                                logStore.warn(
                                    "${item.fileName} / 时间字段未完全对齐：" +
                                        "期望=${formatTime(expected)}，" +
                                        "DATE_MODIFIED=${formatTime(result.dateModifiedSeconds?.times(1000))}，" +
                                        "文件=${formatTime(result.backingFileModifiedAt)}"
                                )
                            }
                        }
                        result
                    }

                    val mediaUri = if (deleteAfterSave) {
                        withContext(Dispatchers.IO) { mediaStoreUri(current) }
                    } else {
                        null
                    }
                    if (deleteAfterSave) {
                        deletionTargets += PendingDeletionTarget(
                            itemId = item.id,
                            sourceUri = item.uri,
                            sourceName = item.fileName,
                            mediaUri = mediaUri
                        )
                    }
                    _state.value = _state.value.copy(
                        items = updateItem(index) {
                            it.copy(
                                status = BatchItemStatus.SAVED,
                                outputUri = savedMedia.uri,
                                savedName = savedMedia.displayName.ifBlank { item.outputName },
                                savedSize = savedMedia.size,
                                deletionRequested = deleteAfterSave
                            )
                        }
                    )
                    savedCount++
                } catch (error: Throwable) {
                    saved?.let { MediaStoreSaver.delete(application, it.uri) }
                    logError("${item.fileName} 转换失败", error)
                    _state.value = _state.value.copy(
                        items = updateItem(index) {
                            it.copy(
                                status = BatchItemStatus.FAILED
                            )
                        }
                    )
                } finally {
                    prepared?.taskDirectory?.deleteRecursively()
                }
                }

                if (deleteAfterSave && deletionTargets.isNotEmpty()) {
                    logStore.info(
                        "转换批次 ${chunkIndex + 1}/${workChunks.size} 完成，" +
                            "请求删除 ${deletionTargets.size} 个源文件"
                    )
                    requestDeletionBatch(
                        targets = deletionTargets,
                        batchNumber = chunkIndex + 1,
                        totalBatches = workChunks.size
                    )
                    _state.value = _state.value.copy(
                        phase = UiPhase.CONVERTING,
                        stage = ConversionStage.ANALYZING,
                        pendingDeletion = null
                    )
                }
            }

            val skippedCount = _state.value.skippedCount
            if (savedCount == 0 && skippedCount == 0) {
                _state.value = _state.value.copy(
                    phase = UiPhase.FAILED,
                    stage = null,
                    errorMessage = "所有文件均转换失败，源文件已保留。"
                )
            } else if (savedCount == 0 && skippedCount == plannedItems.size) {
                completeBatch(emptySet(), deletionRequested = false)
            } else {
                completeBatch(emptySet(), deletionRequested = deleteAfterSave)
            }
        }
    }

    fun onDeleteRequestLaunched(id: Long, systemDialogLaunched: Boolean) {
        val pending = _state.value.pendingDeletion ?: return
        if (pending.id != id) return
        val prefix = if (_state.value.phase == UiPhase.DELETING_DUPLICATES) {
            "重复项删除"
        } else {
            "源文件删除"
        }
        logStore.info(
            if (systemDialogLaunched) {
                "$prefix：已启动系统批量删除确认，" +
                    "${pending.targets.count { it.mediaUri != null }} 项"
            } else {
                "$prefix：系统删除 URI 不可用，尝试直接删除"
            }
        )
        _state.value = _state.value.copy(pendingDeletion = pending.copy(launched = true))
    }

    fun onSystemDeleteResult(deleted: Boolean) {
        val pending = _state.value.pendingDeletion
        if (pending == null) {
            logStore.warn("系统删除返回时找不到待处理目标")
            return
        }
        logStore.info("系统删除确认结果：${if (deleted) "成功" else "取消或拒绝"}")
        if (_state.value.phase == UiPhase.DELETING_DUPLICATES) {
            if (!deleted) {
                cancelDuplicateCleanup()
                return
            }
            scope.launch {
                val completed = pending.targets
                    .filter { it.mediaUri != null }
                    .mapTo(mutableSetOf()) { it.itemId }
                pending.targets.filter { it.mediaUri == null }.forEach { target ->
                    if (deleteDirectly(target.sourceUri)) completed += target.itemId
                }
                finishDuplicateDeletionBatch(pending, completed)
            }
            return
        }
        if (!deleted) {
            cancelConversion("删除已取消，后续照片未处理，已完成结果已保留")
            return
        }
        scope.launch {
            val completed = pending.targets
                .filter { it.mediaUri != null }
                .mapTo(mutableSetOf()) { it.itemId }
            pending.targets.filter { it.mediaUri == null }.forEach { target ->
                if (deleteDirectly(target.sourceUri)) completed += target.itemId
            }
            finishDeletionBatch(pending, completed)
        }
    }

    fun deleteSourcesDirectly() {
        val pending = _state.value.pendingDeletion ?: return
        scope.launch {
            val deleted = mutableSetOf<String>()
            pending.targets.forEach { target ->
                if (deleteDirectly(target.sourceUri)) deleted += target.itemId
            }
            if (_state.value.phase == UiPhase.DELETING_DUPLICATES) {
                finishDuplicateDeletionBatch(pending, deleted)
            } else {
                finishDeletionBatch(pending, deleted)
            }
        }
    }

    private fun requestNextDuplicateDeletionBatch() {
        if (duplicateDeletionQueue.isEmpty()) {
            completeDuplicateCleanup()
            return
        }
        val state = _state.value
        val processed = state.duplicateDeletedCount + state.duplicateFailedCount
        val totalBatches = (
            (state.duplicateToDeleteCount + WORK_CHUNK_SIZE - 1) / WORK_CHUNK_SIZE
            ).coerceAtLeast(1)
        val batch = duplicateDeletionQueue.take(WORK_CHUNK_SIZE)
        duplicateDeletionQueue = duplicateDeletionQueue.drop(batch.size)
        _state.value = state.copy(
            phase = UiPhase.DELETING_DUPLICATES,
            pendingDeletion = PendingBatchDeletion(
                id = ++deletionRequestId,
                targets = batch,
                batchNumber = processed / WORK_CHUNK_SIZE + 1,
                totalBatches = totalBatches
            )
        )
    }

    private fun finishDuplicateDeletionBatch(
        pending: PendingBatchDeletion,
        deletedItemIds: Set<String>
    ) {
        val failed = pending.targets.size - deletedItemIds.size
        val state = _state.value
        _state.value = state.copy(
            duplicateDeletedCount = state.duplicateDeletedCount + deletedItemIds.size,
            duplicateFailedCount = state.duplicateFailedCount + failed,
            pendingDeletion = null
        )
        if (deletedItemIds.isNotEmpty()) {
            logStore.success("重复项第 ${pending.batchNumber}/${pending.totalBatches} 批删除完成，${deletedItemIds.size} 张")
        }
        if (failed > 0) {
            logStore.warn("重复项第 ${pending.batchNumber}/${pending.totalBatches} 批有 $failed 张未删除")
        }
        requestNextDuplicateDeletionBatch()
    }

    private fun cancelDuplicateCleanup() {
        duplicateDeletionQueue = emptyList()
        val state = _state.value
        logStore.warn("重复项清理已取消，后续重复照片未被删除")
        _state.value = state.copy(
            phase = UiPhase.CANCELLED,
            pendingDeletion = null,
            errorMessage = "重复项清理已取消，已删除 ${state.duplicateDeletedCount} 张"
        )
    }

    private fun completeDuplicateCleanup() {
        val state = _state.value
        _state.value = state.copy(
            phase = UiPhase.DUPLICATES_DONE,
            pendingDeletion = null,
            errorMessage = null
        )
        logStore.success(
            "重复项清理完成：删除 ${state.duplicateDeletedCount} 张，失败 ${state.duplicateFailedCount} 张"
        )
    }

    private suspend fun requestDeletionBatch(
        targets: List<PendingDeletionTarget>,
        batchNumber: Int,
        totalBatches: Int
    ) {
        val completion = CompletableDeferred<Boolean>()
        deletionCompletion = completion
        _state.value = _state.value.copy(
            phase = UiPhase.AWAITING_DELETE,
            stage = null,
            pendingDeletion = PendingBatchDeletion(
                id = ++deletionRequestId,
                targets = targets,
                batchNumber = batchNumber,
                totalBatches = totalBatches
            )
        )
        try {
            completion.await()
        } finally {
            if (deletionCompletion === completion) deletionCompletion = null
        }
    }

    private fun finishDeletionBatch(
        pending: PendingBatchDeletion,
        deletedItemIds: Set<String>
    ) {
        val targetIds = pending.targets.mapTo(mutableSetOf()) { it.itemId }
        _state.value = _state.value.copy(
            phase = UiPhase.CONVERTING,
            items = _state.value.items.map { item ->
                if (item.id in targetIds) {
                    item.copy(
                        deletionRequested = true,
                        sourceDeleted = item.sourceDeleted || item.id in deletedItemIds
                    )
                } else {
                    item
                }
            },
            stage = ConversionStage.ANALYZING,
            pendingDeletion = null
        )
        deletionCompletion?.complete(true)
    }

    private fun cancelConversion(message: String) {
        logStore.warn(message)
        val completion = deletionCompletion
        deletionCompletion = null
        completion?.cancel(CancellationException(message))
        conversionJob?.cancel(CancellationException(message))
        conversionJob = null
        _state.value = _state.value.copy(
            phase = UiPhase.CANCELLED,
            items = _state.value.items.map { item ->
                if (item.status == BatchItemStatus.QUEUED) {
                    item.copy(status = BatchItemStatus.CANCELLED)
                } else {
                    item
                }
            },
            stage = null,
            pendingDeletion = null,
            errorMessage = message
        )
    }

    fun reset() {
        if (_state.value.isBusy) return
        val deleteSetting = _state.value.deleteSourceAfterSave
        itemsBeforeScan = emptyList()
        duplicateItemsBeforeScan = emptyList()
        duplicateDeletionQueue = emptyList()
        _state.value = UiState(deleteSourceAfterSave = deleteSetting)
    }

    private fun completeBatch(deletedItemIds: Set<String>, deletionRequested: Boolean) {
        val items = _state.value.items.map { item ->
            if (item.status == BatchItemStatus.SAVED) {
                item.copy(
                    deletionRequested = deletionRequested,
                    sourceDeleted = item.sourceDeleted || item.id in deletedItemIds
                )
            } else {
                item
            }
        }
        _state.value = _state.value.copy(
            phase = UiPhase.SUCCESS,
            items = items,
            stage = null,
            pendingDeletion = null
        )
        val saved = items.count { it.status == BatchItemStatus.SAVED }
        val skipped = items.count { it.status == BatchItemStatus.SKIPPED }
        val deleted = items.count { it.sourceDeleted }
        val failed = items.count { it.status == BatchItemStatus.FAILED }
        logStore.success(
            "批量任务完成：成功 $saved，跳过 $skipped，失败 $failed，已删除源文件 $deleted"
        )
    }

    private suspend fun prepareSource(uri: Uri, expectedName: String): PreparedSource {
        val context = application
        val resolver = context.contentResolver
        var displayName = expectedName
        var declaredSize = -1L
        var lastModified = -1L
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                displayName = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: displayName
                if (!cursor.isNull(1)) declaredSize = cursor.getLong(1)
            }
        }
        try {
            resolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    lastModified = cursor.getLong(0)
                }
            }
        } catch (_: Exception) {
            // Optional provider column.
        }
        val originalTimes = resolveOriginalTimes(
            uri = uri,
            fileName = displayName,
            fileSize = declaredSize,
            providerModifiedAt = lastModified
        )

        val taskDirectory = File(
            context.cacheDir,
            "livephoto/${UUID.randomUUID()}"
        ).apply { mkdirs() }
        val sourceFile = File(taskDirectory, "source.jpg")
        try {
            resolver.openInputStream(uri)?.use { input ->
                sourceFile.outputStream().buffered(256 * 1024).use { output ->
                    input.copyTo(output, 256 * 1024)
                }
            } ?: throw LivePhotoException("无法读取所选文件，请重新选择。")
            if (declaredSize >= 0 && sourceFile.length() != declaredSize) {
                throw LivePhotoException(
                    "文件读取不完整。",
                    "Declared size $declaredSize, copied ${sourceFile.length()}"
                )
            }
            val inspection = LivePhotoAnalyzer.analyze(sourceFile, displayName)
            val sourceVideo = File(taskDirectory, "source_video.mp4")
            MediaProbe.extractVideo(sourceFile, inspection, sourceVideo)
            val videoInfo = MediaProbe.inspectVideo(sourceVideo)
            val exifCaptureTime = readExifCaptureTime(sourceFile)
            val mediaCaptureTime = originalTimes.takenAt
            val videoCaptureTime = readVideoCaptureTime(sourceVideo)
            val captureTime = exifCaptureTime
                ?: mediaCaptureTime
                ?: videoCaptureTime
                ?: originalTimes.modifiedAt
            captureTime?.let(sourceFile::setLastModified)
            return PreparedSource(
                uri = uri,
                fileName = displayName,
                fileSize = sourceFile.length(),
                inspection = inspection,
                videoInfo = videoInfo,
                outputName = LivePhotoConverter.suggestedOutputName(displayName),
                taskDirectory = taskDirectory,
                sourceFile = sourceFile,
                captureTime = captureTime,
                originalModifiedAt = originalTimes.modifiedAt,
                originalTakenAt = originalTimes.takenAt
            )
        } catch (error: Throwable) {
            taskDirectory.deleteRecursively()
            throw error
        }
    }

    private fun logSourceDetails(source: PreparedSource, index: Int, total: Int) {
        logStore.success(
            "文件 ${index + 1}/$total 可转换：${source.fileName}，${source.fileSize} 字节"
        )
        logStore.info("${source.fileName} / SHA-256：${source.inspection.sha256}")
        logStore.info(
            "${source.fileName} / 视频 ${source.inspection.videoStart}.." +
                "${source.inspection.videoEnd}，${source.inspection.videoLength} 字节"
        )
        logStore.info(
            if (source.inspection.trailer != null) {
                "${source.fileName} / 输入 ${source.inspection.inputLayout}，尾标=" +
                    source.inspection.trailer.fields.joinToString(" | ")
            } else {
                "${source.fileName} / 输入 ${source.inspection.inputLayout}，" +
                    "时间戳=${source.inspection.motionPhotoTimestampUs}us"
            }
        )
        logStore.info(
            "${source.fileName} / GainMap=${source.inspection.layout.gainMapLength ?: "无"}，" +
                "GainMap尾随=${source.inspection.layout.gainMapTrailingLength} B，" +
                "MPF=${source.inspection.mpf?.numberOfImages ?: 0}"
        )
        logStore.info(
            "${source.fileName} / 视频轨=${source.videoInfo.videoMime}，" +
                "音频=${source.videoInfo.audioMime ?: "无"}"
        )
        logStore.info(
            "${source.fileName} / 拍摄时间=${formatTime(source.captureTime)}；" +
                "原图修改=${formatTime(source.originalModifiedAt)}，" +
                "MediaStore拍摄=${formatTime(source.originalTakenAt)}"
        )
    }

    private fun queryDisplayInfo(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "source.jpg"
        var size = -1L
        try {
            application.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    name = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: name
                    if (!cursor.isNull(1)) size = cursor.getLong(1)
                }
            }
        } catch (error: Exception) {
            logStore.warn("读取 $uri 的文件信息失败：${error.message}")
        }
        return name to size
    }

    private fun resolveOriginalTimes(
        uri: Uri,
        fileName: String,
        fileSize: Long,
        providerModifiedAt: Long
    ): OriginalTimes {
        val direct = queryTimesFromUri(uri)
        var modifiedAt = direct?.modifiedAt
            ?: providerModifiedAt.takeIf { it > 0 }
        var takenAt = direct?.takenAt

        if (uri.path?.contains("picker", ignoreCase = true) == true) {
            val id = uri.lastPathSegment?.toLongOrNull()
            if (id != null) {
                listOf(
                    MediaStore.VOLUME_EXTERNAL_PRIMARY,
                    MediaStore.VOLUME_EXTERNAL
                ).forEach { volume ->
                    if (modifiedAt != null && takenAt != null) return@forEach
                    val candidate = ContentUris.withAppendedId(
                        MediaStore.Images.Media.getContentUri(volume),
                        id
                    )
                    val times = queryTimesFromUri(candidate) ?: return@forEach
                    modifiedAt = modifiedAt ?: times.modifiedAt
                    takenAt = takenAt ?: times.takenAt
                }
            }
        }

        if (modifiedAt == null || takenAt == null) {
            val fromLibrary = queryTimesFromLibrary(uri, fileName, fileSize)
            modifiedAt = modifiedAt ?: fromLibrary?.modifiedAt
            takenAt = takenAt ?: fromLibrary?.takenAt
        }
        return OriginalTimes(modifiedAt, takenAt)
    }

    private fun readExifCaptureTime(file: File): Long? {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val candidates = listOf(
                ExifInterface.TAG_DATETIME_ORIGINAL to
                    ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED to
                    ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
                ExifInterface.TAG_DATETIME to ExifInterface.TAG_OFFSET_TIME
            )
            candidates.firstNotNullOfOrNull { (dateTag, offsetTag) ->
                CaptureTimeParser.parseExif(
                    exif.getAttribute(dateTag),
                    exif.getAttribute(offsetTag)
                )
            }
        } catch (error: Exception) {
            logStore.warn("读取 Exif 拍摄时间失败：${error.message}")
            null
        }
    }

    private fun readVideoCaptureTime(videoFile: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            CaptureTimeParser.parseVideo(
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            )
        } catch (error: Exception) {
            logStore.warn("读取视频拍摄时间失败：${error.message}")
            null
        } finally {
            retriever.release()
        }
    }

    private fun queryTimesFromUri(uri: Uri): OriginalTimes? {
        return try {
            application.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.Images.Media.DATE_MODIFIED,
                    MediaStore.Images.Media.DATE_TAKEN
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) null
                else {
                    val modified = if (cursor.isNull(0)) null else cursor.getLong(0) * 1000L
                    val taken = if (cursor.isNull(1)) null else cursor.getLong(1)
                    OriginalTimes(modified?.takeIf { it > 0 }, taken?.takeIf { it > 0 })
                }
            }
        } catch (error: Exception) {
            logStore.warn("读取源图日期失败：${error.message}")
            null
        }
    }

    private fun queryTimesFromLibrary(
        uri: Uri,
        fileName: String,
        fileSize: Long
    ): OriginalTimes? {
        val resolver = application.contentResolver
        val projection = arrayOf(
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.DATE_TAKEN
        )
        fun query(selection: String, args: Array<String>): OriginalTimes? {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                if (cursor.count != 1 || !cursor.moveToFirst()) return null
                val modified = if (cursor.isNull(0)) null else cursor.getLong(0) * 1000L
                val taken = if (cursor.isNull(1)) null else cursor.getLong(1)
                return OriginalTimes(modified?.takeIf { it > 0 }, taken?.takeIf { it > 0 })
            }
            return null
        }

        return try {
            val rawPath = extractProviderPath(uri)
            if (rawPath != null) {
                @Suppress("DEPRECATION")
                query("${MediaStore.Images.Media.DATA}=?", arrayOf(rawPath))?.let {
                    return it
                }
            }
            if (fileSize >= 0) {
                query(
                    "${MediaStore.Images.Media.DISPLAY_NAME}=? AND " +
                        "${MediaStore.Images.Media.SIZE}=?",
                    arrayOf(fileName, fileSize.toString())
                )
            } else {
                null
            }
        } catch (error: Exception) {
            logStore.warn("从媒体库读取源图日期失败：${error.message}")
            null
        }
    }

    private fun mediaStoreUri(source: PreparedSource): Uri? {
        val sourceUri = source.uri
        logStore.info(
            "${source.fileName} / 删除 URI：authority=${sourceUri.authority}, path=${sourceUri.path}"
        )
        val pickerUri = sourceUri.path?.contains("picker", ignoreCase = true) == true
        if (sourceUri.authority == MediaStore.AUTHORITY && !pickerUri) {
            logStore.info("${source.fileName} / 已是 MediaStore URI")
            return sourceUri
        }
        if (pickerUri) {
            resolvePickerMediaUri(source)?.let { resolved ->
                logStore.success("${source.fileName} / Photo Picker URI 已转换为具体媒体 ID")
                return resolved
            }
        }
        try {
            MediaStore.getMediaUri(application, sourceUri)?.let { mapped ->
                logStore.success("${source.fileName} / 已映射为 MediaStore URI")
                return mapped
            }
        } catch (error: Exception) {
            logStore.warn("${source.fileName} / URI 映射失败：${error.message}")
        }

        val pathMatches = queryMediaStoreCandidates(source, matchModifiedTime = true)
        if (pathMatches.size == 1) {
            logStore.success("${source.fileName} / 本地媒体库唯一匹配")
            return pathMatches.first()
        }
        if (pathMatches.size > 1) {
            logStore.warn("${source.fileName} / 有 ${pathMatches.size} 个媒体库匹配项，放弃猜测")
            return null
        }
        val fallback = queryMediaStoreCandidates(source, matchModifiedTime = false)
        if (fallback.size == 1) {
            logStore.success("${source.fileName} / 按名称和大小唯一匹配")
            return fallback.first()
        }
        logStore.warn(
            "${source.fileName} / 未找到唯一 MediaStore 项，可能来自云相册，源文件将保留"
        )
        return null
    }

    private fun resolvePickerMediaUri(source: PreparedSource): Uri? {
        val mediaId = source.uri.lastPathSegment?.toLongOrNull() ?: run {
            logStore.warn("${source.fileName} / Photo Picker URI 中没有数字媒体 ID")
            return null
        }
        val context = application
        val resolver = context.contentResolver
        val volumes = listOf(
            MediaStore.VOLUME_EXTERNAL_PRIMARY,
            MediaStore.VOLUME_EXTERNAL
        )
        volumes.forEach { volume ->
            val candidate = ContentUris.withAppendedId(
                MediaStore.Images.Media.getContentUri(volume),
                mediaId
            )
            try {
                resolver.query(
                    candidate,
                    arrayOf(MediaStore.Images.Media._ID),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        logStore.info("${source.fileName} / 删除 ID=$mediaId，volume=$volume")
                        return candidate
                    }
                }
            } catch (error: Exception) {
                logStore.warn(
                    "${source.fileName} / 查询 volume=$volume ID=$mediaId 失败：" +
                        error.message
                )
            }
        }
        return null
    }

    private fun queryMediaStoreCandidates(
        source: PreparedSource,
        matchModifiedTime: Boolean
    ): List<Uri> {
        val resolver = application.contentResolver
        val result = linkedMapOf<Long, Uri>()
        fun query(selection: String, args: Array<String>) {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                args,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    result[id] = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                }
            }
        }

        return try {
            extractProviderPath(source.uri)?.let { path ->
                @Suppress("DEPRECATION")
                query("${MediaStore.Images.Media.DATA}=?", arrayOf(path))
            }
            if (result.isEmpty()) {
                val selection = buildString {
                    append(MediaStore.Images.Media.DISPLAY_NAME).append("=? AND ")
                    append(MediaStore.Images.Media.SIZE).append("=?")
                    if (matchModifiedTime) {
                        append(" AND ").append(MediaStore.Images.Media.DATE_MODIFIED).append("=?")
                    }
                }
                val args = mutableListOf(source.fileName, source.fileSize.toString())
                if (matchModifiedTime) {
                    args += (source.sourceFile.lastModified() / 1000L).toString()
                }
                query(selection, args.toTypedArray())
            }
            result.values.toList()
        } catch (error: Exception) {
            logStore.warn("${source.fileName} / 查询本地媒体库失败：${error.message}")
            emptyList()
        }
    }

    private fun extractProviderPath(uri: Uri): String? {
        val path = uri.path ?: return null
        val marker = "/raw/"
        if (!path.contains(marker)) return null
        return path.substringAfter(marker).takeIf { it.startsWith("/storage/") }
    }

    private fun updateItem(
        index: Int,
        transform: (BatchItemUi) -> BatchItemUi
    ): List<BatchItemUi> {
        val items = _state.value.items.toMutableList()
        if (index !in items.indices) return items
        items[index] = transform(items[index])
        return items
    }

    private fun deleteDirectly(uri: Uri): Boolean {
        return try {
            val context = application
            val resolver = context.contentResolver
            if (DocumentsContract.isDocumentUri(context, uri)) {
                DocumentsContract.deleteDocument(resolver, uri)
            } else {
                resolver.delete(uri, null, null) > 0
            }
        } catch (error: Exception) {
            logError("直接删除失败：$uri", error)
            false
        }
    }

    private fun verifyVideoMatches(source: VideoInfo, output: VideoInfo) {
        if (source.videoMime != output.videoMime) {
            throw LivePhotoException(
                "输出视频编码校验失败，源文件已保留。",
                "Video MIME changed: ${source.videoMime} -> ${output.videoMime}"
            )
        }
        if ((source.audioMime == null) != (output.audioMime == null)) {
            throw LivePhotoException(
                "输出音频轨校验失败，源文件已保留。",
                "Audio track presence changed"
            )
        }
    }

    private fun logError(prefix: String, error: Throwable) {
        logStore.error("$prefix：${error.logText()}")
    }

    private fun cleanupOldTasks() {
        try {
            val root = File(application.cacheDir, "livephoto")
            if (!root.exists()) return
            val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            root.listFiles()?.forEach { task ->
                if (task.isDirectory && task.lastModified() < cutoff) task.deleteRecursively()
            }
        } catch (error: Exception) {
            logError("清理旧缓存失败", error)
        }
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }
}

internal fun Throwable.userText(): String = when (this) {
    is LivePhotoException -> userMessage
    is SecurityException -> "没有读取或写入该文件的权限，请重新选择。"
    else -> message?.takeIf { it.isNotBlank() }?.let { "处理失败：$it" }
        ?: "处理失败，源文件已保留。"
}

internal fun Throwable.logText(): String = when (this) {
    is LivePhotoException ->
        "${this::class.simpleName}: $userMessage" + (detail?.let { " [$it]" } ?: "")
    else -> "${this::class.simpleName}: ${message ?: "无详细信息"}"
}

internal fun stageLabel(stage: ConversionStage): String = when (stage) {
    ConversionStage.ANALYZING -> "分析文件"
    ConversionStage.REWRITING_METADATA -> "生成元数据"
    ConversionStage.VALIDATING_STRUCTURE -> "校验结构与媒体"
    ConversionStage.SAVING_TO_GALLERY -> "写入系统相册"
    ConversionStage.VERIFYING_COPY -> "回读验证"
}

private fun formatTime(epochMillis: Long?): String {
    if (epochMillis == null || epochMillis <= 0) return "未知"
    return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(epochMillis))
}
