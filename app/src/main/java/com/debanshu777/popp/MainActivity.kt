package com.debanshu777.popp

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import com.debanshu777.popp.ui.features.camera.CameraScreen
import com.debanshu777.popp.ui.features.gallery.GalleryScreen
import com.debanshu777.popp.ui.features.permissions.PermissionsScreen
import com.debanshu777.popp.ui.theme.PoppTheme
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PoppTheme {
                val requiredPermissions = remember {
                    buildList {
                        add(Manifest.permission.CAMERA)
                        add(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            add(Manifest.permission.READ_MEDIA_IMAGES)
                            add(Manifest.permission.READ_MEDIA_VIDEO)
                        } else {
                            add(Manifest.permission.READ_EXTERNAL_STORAGE)
                        }
                    }
                }
                
                val permissionStates = rememberMultiplePermissionsState(
                    permissions = requiredPermissions
                )
                
                val allPermissionsGranted = permissionStates.allPermissionsGranted
                
                if (allPermissionsGranted) {
                    MainContent()
                } else {
                    PermissionsScreen(
                        permissionStates = permissionStates,
                        onAllPermissionsGranted = {
                            // Permissions granted, will automatically show main content via recomposition
                        },
                        onOpenAppSettings = {
                            openAppSettings()
                        }
                    )
                }
            }
        }
    }
    
    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }
    
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun MainContent() {
        val scaffoldState = rememberBottomSheetScaffoldState()
        BottomSheetScaffold(
            scaffoldState = scaffoldState,
            sheetPeekHeight = 0.dp,
            sheetContent = {
                Text(text = "Hello")
            },
        ) { _ ->
            val pagerState = rememberPagerState(
                pageCount = {
                    2
                })
            HorizontalPager(state = pagerState) { page ->
                when (page) {
                    0 -> CameraScreen()
                    1 -> GalleryScreen()
                }
            }
        }
    }
}
