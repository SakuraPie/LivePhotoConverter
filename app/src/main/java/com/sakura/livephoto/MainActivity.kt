package com.sakura.livephoto

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.sakura.livephoto.ui.ConversionViewModel
import com.sakura.livephoto.ui.ConverterScreen
import com.sakura.livephoto.ui.LogLevel
import com.sakura.livephoto.ui.theme.LivePhotoConverterTheme

class MainActivity : ComponentActivity() {
    private val viewModel: ConversionViewModel by viewModels {
        ConversionViewModel.Factory(application)
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.recordUiEvent(LogLevel.INFO, "图库选择结果：${uris.size} 个文件")
            viewModel.selectSources(uris, writePermissionGranted = false)
        } else {
            viewModel.recordUiEvent(LogLevel.INFO, "用户取消图库选择")
        }
    }

    private val imagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.recordUiEvent(
            if (granted) LogLevel.SUCCESS else LogLevel.WARN,
            if (granted) {
                "照片读取权限已授予，可解析 MediaStore 删除项"
            } else {
                "照片读取权限被拒绝，仍可转换，但可能无法自动删除图库源文件"
            }
        )
        launchGallery()
    }

    private val scanPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.recordUiEvent(LogLevel.SUCCESS, "全相册扫描权限已授予")
            viewModel.scanAllGallery()
        } else {
            viewModel.onScanPermissionDenied()
        }
    }

    private val duplicateScanPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.recordUiEvent(LogLevel.SUCCESS, "重复照片扫描权限已授予")
            viewModel.scanDuplicatePhotos()
        } else {
            viewModel.onDuplicateScanPermissionDenied()
        }
    }

    private val deleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.recordUiEvent(
            LogLevel.INFO,
            "系统删除确认返回：resultCode=${result.resultCode}"
        )
        viewModel.onSystemDeleteResult(result.resultCode == RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LivePhotoConverterTheme {
                LivePhotoApp()
            }
        }
    }

    @Composable
    private fun LivePhotoApp() {
        val state by viewModel.state.collectAsState()
        val logs by viewModel.logs.collectAsState()

        LaunchedEffect(state.pendingDeletion?.id) {
            val request = state.pendingDeletion ?: return@LaunchedEffect
            if (request.launched) return@LaunchedEffect
            val mediaUris = request.targets.mapNotNull { it.mediaUri }.distinct()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mediaUris.isNotEmpty()) {
                try {
                    val pendingIntent = MediaStore.createDeleteRequest(
                        contentResolver,
                        mediaUris
                    )
                    viewModel.recordUiEvent(LogLevel.INFO, "打开系统删除确认窗口")
                    deleteLauncher.launch(
                        IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                    )
                    viewModel.onDeleteRequestLaunched(request.id, systemDialogLaunched = true)
                    return@LaunchedEffect
                } catch (error: Exception) {
                    viewModel.recordUiEvent(
                        LogLevel.WARN,
                        "系统删除请求不可用，尝试直接删除：${error.message}"
                    )
                }
            }
            viewModel.onDeleteRequestLaunched(request.id, systemDialogLaunched = false)
            viewModel.deleteSourcesDirectly()
        }

        ConverterScreen(
            state = state,
            logs = logs,
            onPickFile = ::requestImageAccessThenPick,
            onScanGallery = ::requestImageAccessThenScan,
            onConvert = viewModel::convert,
            onDeleteToggle = viewModel::setDeleteSourceAfterSave,
            onClearLogs = viewModel::clearLogs,
            onCancelScan = viewModel::cancelScan,
            onConfirmScan = viewModel::confirmScanAndConvert,
            onCancelScanConfirmation = viewModel::cancelScanConfirmation,
            onScanDuplicates = ::requestImageAccessThenScanDuplicates,
            onCancelDuplicateScan = viewModel::cancelDuplicateScan,
            onConfirmDuplicateCleanup = viewModel::confirmDuplicateCleanup,
            onCancelDuplicateConfirmation = viewModel::cancelDuplicateCleanupConfirmation
        )
    }

    private fun requestImageAccessThenPick() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.recordUiEvent(LogLevel.INFO, "照片读取权限已具备")
            launchGallery()
        } else {
            imagePermissionLauncher.launch(permission)
        }
    }

    private fun requestImageAccessThenScan() {
        val permission = imageReadPermission()
        if (ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.scanAllGallery()
        } else {
            scanPermissionLauncher.launch(permission)
        }
    }

    private fun requestImageAccessThenScanDuplicates() {
        val permission = imageReadPermission()
        if (ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.scanDuplicatePhotos()
        } else {
            duplicateScanPermissionLauncher.launch(permission)
        }
    }

    private fun imageReadPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun launchGallery() {
        try {
            pickImageLauncher.launch("image/jpeg")
        } catch (error: Exception) {
            viewModel.recordUiEvent(
                LogLevel.ERROR,
                "无法打开系统图库：${error.message}"
            )
        }
    }
}
