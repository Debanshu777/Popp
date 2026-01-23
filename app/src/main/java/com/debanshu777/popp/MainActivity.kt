package com.debanshu777.popp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.ui.unit.dp
import com.debanshu777.popp.ui.features.camera.CameraScreen
import com.debanshu777.popp.ui.features.gallery.GalleryScreen
import com.debanshu777.popp.ui.theme.PoppTheme
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!hasAllPermissions()) {
            requestPermissions(getRequiredPermissions(), 0)
        }
        enableEdgeToEdge()
        setContent {
            PoppTheme {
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
    }

    private fun hasAllPermissions(): Boolean {
        return getRequiredPermissions().all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun getRequiredPermissions(): Array<String> {
        val permissions = mutableListOf<String>().apply {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VIDEO)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        return permissions.toTypedArray()
    }
}
