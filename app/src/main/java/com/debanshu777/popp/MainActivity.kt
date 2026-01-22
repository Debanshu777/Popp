package com.debanshu777.popp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.ui.unit.dp
import com.debanshu777.popp.ui.features.CameraScreen.CameraScreen
import com.debanshu777.popp.ui.theme.PoppTheme

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!hasPermission()) {
            requestPermissions(POPP_PERMISSION, 0)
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
                ) { innerPadding ->
                    CameraScreen()
                }
            }
        }
    }

    private fun hasPermission (): Boolean {
        return POPP_PERMISSION.all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }
    companion object {
        private val POPP_PERMISSION = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
    }
}
