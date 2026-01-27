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
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
import com.debanshu777.popp.navigation.NavigableScreen
import com.debanshu777.popp.ui.features.camera.CameraScreen
import com.debanshu777.popp.ui.features.gallery.GalleryScreen
import com.debanshu777.popp.ui.features.permissions.PermissionsScreen
import com.debanshu777.popp.ui.theme.PoppTheme
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic

private val config =
    SavedStateConfiguration {
        serializersModule =
            SerializersModule {
                polymorphic(NavKey::class) {
                    subclass(NavigableScreen.Camera::class, NavigableScreen.Camera.serializer())
                    subclass(NavigableScreen.Gallery::class, NavigableScreen.Gallery.serializer())
                }
            }
    }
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
        val backStack = rememberNavBackStack(config,NavigableScreen.Camera)
        Scaffold { innerPadding ->
            NavDisplay(
                modifier = Modifier.padding(bottom = innerPadding.calculateBottomPadding()),
                backStack = backStack,
                transitionSpec = {
                    slideInHorizontally { it } togetherWith
                            slideOutHorizontally { -it }
                },
                popTransitionSpec = {
                    slideInHorizontally { -it } togetherWith
                            slideOutHorizontally { it }
                },
                predictivePopTransitionSpec = {
                    slideInHorizontally { -it } togetherWith
                            slideOutHorizontally { it }
                },
                onBack = { backStack.removeLastOrNull() },
                entryDecorators =
                    listOf(
                        rememberSaveableStateHolderNavEntryDecorator(),
                        rememberViewModelStoreNavEntryDecorator(),
                    ),
                entryProvider = entryProvider {
                    entry<NavigableScreen.Camera> {
                        CameraScreen(
                            onNavigateToGallery = { backStack.add(NavigableScreen.Gallery) }
                        )
                    }
                    entry<NavigableScreen.Gallery> {
                        GalleryScreen()
                    }
                }
            )
        }
    }
}
