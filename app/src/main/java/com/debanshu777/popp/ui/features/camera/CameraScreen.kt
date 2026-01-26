package com.debanshu777.popp.ui.features.camera

import android.annotation.SuppressLint
import androidx.annotation.OptIn
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.TorchState
import androidx.camera.core.ZoomState
import androidx.camera.video.Recording
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconButtonShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch

@OptIn(ExperimentalZeroShutterLag::class)
@SuppressLint("MissingPermission")
@Composable
fun CameraScreen(
    viewModel: CameraViewModel = hiltViewModel(),
    onNavigateToGallery: () -> Unit = {}
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    val surfaceRequest by viewModel.surfaceRequest.collectAsState()
    val useFront by viewModel.useFront.collectAsState()
    val activeRecording by viewModel.activeRecording.collectAsState()
    val selectedMode by viewModel.selectedMode.collectAsState()
    val flashEnabled by viewModel.flashEnabled.collectAsState()
    val currentZoom by viewModel.currentZoom.collectAsState()
    val hasFlashUnit by viewModel.hasFlashUnit.collectAsState()
    val camera by viewModel.camera.collectAsState()

    LaunchedEffect(camera, lifecycleOwner) {
        camera?.cameraInfo?.let { cameraInfo ->
            val torchObserver = Observer<Int> { torchState ->
                viewModel.updateFlashState(torchState == TorchState.ON)
            }
            val zoomObserver = Observer<ZoomState> { zoomState ->
                viewModel.updateZoomState(zoomState.zoomRatio)
            }
            
            cameraInfo.torchState.observe(lifecycleOwner, torchObserver)
            cameraInfo.zoomState.observe(lifecycleOwner, zoomObserver)
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        viewModel.snackbarMessage.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LifecycleStartEffect(useFront) {
        viewModel.startCamera(lifecycleOwner)
        onStopOrDispose {
            viewModel.stopCamera()
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState
            )
        },
        topBar = {
            PoppAppBar(onNavigateToGallery)
        },
        bottomBar = {
            ModeSelectorRow(
                selectedMode = selectedMode,
                activeRecording = activeRecording,
                onModeSelected = { viewModel.setMode(it) },
                toggleCamera = viewModel::toggleCamera,
                capturePhoto = viewModel::capturePhoto,
                toggleRecording = viewModel::toggleRecording,
                toggleFlash = viewModel::toggleFlash,
                cycleZoom = viewModel::cycleZoom,
                flashEnabled = flashEnabled,
                currentZoom = currentZoom,
                hasFlashUnit = hasFlashUnit
            )
        }
    ) { _ ->
        surfaceRequest?.let { request ->
            CameraXViewfinder(
                surfaceRequest = request,
                modifier = Modifier.fillMaxSize()
            )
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
    activeRecording: Recording?,
    onModeSelected: (CameraMode) -> Unit,
    toggleCamera: () -> Unit,
    capturePhoto: () -> Unit,
    toggleRecording: () -> Unit,
    toggleFlash: () -> Unit,
    cycleZoom: () -> Unit,
    flashEnabled: Boolean,
    currentZoom: Float,
    hasFlashUnit: Boolean
) {
    val modes = listOf(CameraMode.Video, CameraMode.Photo, CameraMode.Duel)
    val selectedTabIndex = modes.indexOf(selectedMode)
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            floatingActionButton = {
                FloatingToolbarDefaults.VibrantFloatingActionButton(
                    onClick = {
                        when (selectedMode) {
                            CameraMode.Photo -> capturePhoto()
                            CameraMode.Video, CameraMode.Duel -> toggleRecording()
                        }
                    },
                ) {
                    Icon(
                        when {
                            selectedMode == CameraMode.Photo -> Icons.Default.PhotoCamera
                            activeRecording != null -> Icons.Default.Stop
                            else -> Icons.Default.RadioButtonUnchecked
                        }, contentDescription = null
                    )
                }
            },
        ) {
            // Flash button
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
        SecondaryTabRow(
            selectedTabIndex = selectedTabIndex,
            divider = {}
        ) {
            modes.forEachIndexed { index, mode ->
                Tab(
                    selected = selectedTabIndex == index,
                    onClick = { onModeSelected(mode) },
                    enabled = true,
                    text = {
                        Text(
                            mode.name,
                            fontWeight = if (selectedTabIndex == index) FontWeight.Bold else FontWeight.Normal
                        )
                    },
                    selectedContentColor = MaterialTheme.colorScheme.primary,
                    unselectedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    interactionSource = null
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