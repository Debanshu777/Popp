package com.debanshu777.popp.ui.features.camera

import android.annotation.SuppressLint
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PictureInPicture
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialShapes.Companion.Cookie12Sided
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.debanshu777.popp.ui.features.camera.dual.DualLayout
import com.debanshu777.popp.ui.features.camera.dual.DualPreviewSurface
import com.debanshu777.popp.ui.features.camera.dual.PipDragOverlay

@OptIn(ExperimentalZeroShutterLag::class)
@SuppressLint("MissingPermission")
@Composable
fun CameraScreen(
    viewModel: CameraViewModel = hiltViewModel(),
    onNavigateToGallery: () -> Unit = {}
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    val uiState by viewModel.uiState.collectAsState()
    val surfaceRequest by viewModel.surfaceRequest.collectAsState()
    val activeRecording by viewModel.activeRecording.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) {
        viewModel.snackbarMessage.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    // Re-bind only when bindings actually change (lens facing, dual flag).
    // GL primary/PiP swap (dualBackPrimary) does NOT rebind — handled by renderer flag.
    LifecycleStartEffect(uiState.useFront, uiState.useDualCamera) {
        viewModel.startCamera(lifecycleOwner)
        onStopOrDispose {
            viewModel.stopCamera()
        }
    }

    // Push display rotation to the ViewModel whenever orientation changes. Compose owns the
    // canonical rotation source via LocalView.display; ViewModel only caches/forwards.
    // LocalConfiguration recomposes on configuration change, so keying on its orientation
    // value triggers a re-read of the (possibly updated) display rotation.
    val configuration = LocalConfiguration.current
    val view = LocalView.current
    LaunchedEffect(configuration.orientation) {
        @Suppress("DEPRECATION") // view.display.rotation works on all our supported APIs
        val degrees = when (view.display?.rotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        viewModel.setDisplayRotation(degrees)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = { PoppAppBar(onNavigateToGallery) },
        bottomBar = {
            ModeSelectorRow(
                selectedMode = uiState.selectedMode,
                isDualSupported = uiState.isConcurrentCameraSupported,
                useDualCamera = uiState.useDualCamera,
                isRecording = activeRecording != null || uiState.isRecording,
                onModeSelected = viewModel::setMode,
                toggleCamera = viewModel::toggleCamera,
                capturePhoto = viewModel::capturePhoto,
                toggleRecording = viewModel::toggleRecording,
                toggleFlash = viewModel::toggleFlash,
                cycleZoom = viewModel::cycleZoom,
                toggleDualCamera = viewModel::toggleDualCamera,
                flashEnabled = uiState.flashEnabled,
                currentZoom = uiState.currentZoom,
                hasFlashUnit = uiState.hasFlashUnit
            )
        }
    ) { _ ->
        if (uiState.useDualCamera) {
            // GL composite path — own SurfaceView feeds renderer, which composites both
            // cameras into a single texture. Live primary/PiP swap is a renderer flag flip.
            // PipDragOverlay sits in the SAME bounds (padding+clip applied to the Box wrapper
            // so the overlay's canvas-normalized math matches what the renderer draws).
            // Tap on empty area cycles composite layout (PIP rect → circle → vsplit → hsplit
            // → reaction strip). Tap gesture lives on the OUTER Box so PiP-layout taps land
            // on the secondary feed go to the drag overlay instead (overlay sits on top).
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 48.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { viewModel.cycleDualLayout() })
                    }
            ) {
                DualPreviewSurface(
                    onSurfaceReady = viewModel::onDualPreviewSurfaceReady,
                    onSurfaceChanged = viewModel::onDualPreviewSurfaceChanged,
                    onSurfaceDestroyed = viewModel::onDualPreviewSurfaceDestroyed
                )
                if (uiState.dualLayout.supportsPipGesture) {
                    PipDragOverlay(
                        pipNormCenterX = uiState.pipNormCenterX,
                        pipNormCenterY = uiState.pipNormCenterY,
                        pipNormW = uiState.pipNormW,
                        onPlacementLive = viewModel::setPipPlacementLive,
                        onPlacementCommit = viewModel::commitPipPlacement,
                    )
                }
            }
        } else {
            surfaceRequest?.let { request ->
                CameraXViewfinder(
                    surfaceRequest = request,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = 48.dp)
                        .clip(RoundedCornerShape(20.dp))
                )
            }
        }
    }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PoppAppBar(onNavigateToGallery: () -> Unit) {
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors().copy(
            containerColor = Color.Transparent,
        ),
        title = {},
        actions = {
            OutlinedIconButton(
                onClick = onNavigateToGallery,
            ) {
                Icon(
                    Icons.Default.Collections,
                    "Open Gallery"
                )
            }
        }
    )
}

@kotlin.OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModeSelectorRow(
    selectedMode: CameraMode,
    isDualSupported: Boolean,
    useDualCamera: Boolean,
    isRecording: Boolean,
    onModeSelected: (CameraMode) -> Unit,
    toggleCamera: () -> Unit,
    capturePhoto: () -> Unit,
    toggleRecording: () -> Unit,
    toggleFlash: () -> Unit,
    cycleZoom: () -> Unit,
    toggleDualCamera: () -> Unit,
    flashEnabled: Boolean,
    currentZoom: Float,
    hasFlashUnit: Boolean
) {
    val modes = remember { listOf(CameraMode.Photo, CameraMode.Video) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            floatingActionButton = {
                FloatingToolbarDefaults.VibrantFloatingActionButton(
                    shape = Cookie12Sided.toShape(),
                    onClick = {
                        when (selectedMode) {
                            CameraMode.Photo -> capturePhoto()
                            CameraMode.Video -> toggleRecording()
                        }
                    },
                ) {
                    Icon(
                        when {
                            selectedMode == CameraMode.Photo -> Icons.Default.PhotoCamera
                            isRecording -> Icons.Default.Stop
                            else -> Icons.Outlined.Circle
                        }, contentDescription = null
                    )
                }
            },
        ) {
            if (hasFlashUnit) {
                IconButtonWithBadge(
                    onClick = { toggleFlash() },
                    icon = if (flashEnabled) Icons.Default.FlashOn else Icons.Default.FlashOff,
                    contentDescription = "Toggle Flash",
                    showBadge = flashEnabled,
                    badgeText = "ON",
                    isDefault = !flashEnabled
                )
            }

            IconButtonWithBadge(
                onClick = { cycleZoom() },
                icon = Icons.Default.ZoomIn,
                contentDescription = "Cycle Zoom",
                showBadge = currentZoom != 1.0f,
                badgeText = "${String.format("%.1f", currentZoom)}x",
                isDefault = currentZoom == 1.0f
            )

            if (selectedMode == CameraMode.Video && isDualSupported) {
                IconButtonWithBadge(
                    onClick = { toggleDualCamera() },
                    icon = Icons.Default.PictureInPicture,
                    contentDescription = "Toggle Dual Camera",
                    showBadge = useDualCamera,
                    badgeText = "ON",
                    isDefault = !useDualCamera
                )
            }

            FilledIconButton(
                onClick = { toggleCamera() }
            ) {
                Icon(
                    Icons.Default.Cameraswitch,
                    "Switch Camera"
                )
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        SingleChoiceSegmentedButtonRow {
            modes.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = mode == selectedMode,
                    onClick = { onModeSelected(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                    icon = {
                        Icon(
                            imageVector = if (mode == CameraMode.Photo) Icons.Default.PhotoCamera else Icons.Default.Videocam,
                            contentDescription = null
                        )
                    },
                    label = { Text(mode.name) }
                )
            }
        }
    }
}

@Composable
private fun IconButtonWithBadge(
    onClick: () -> Unit,
    icon: ImageVector,
    contentDescription: String?,
    showBadge: Boolean,
    badgeText: String,
    isDefault: Boolean
) {
    Box {
        FilledIconButton(
            onClick = onClick,
            colors = if (isDefault) {
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            } else {
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                )
            }
        ) {
            Icon(
                icon,
                contentDescription = contentDescription
            )
        }
        if (showBadge) {
            Badge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 4.dp, y = (-4).dp)
            ) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 10.sp
                )
            }
        }
    }
}
