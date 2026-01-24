package com.debanshu777.popp.ui.features.permissions

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.MultiplePermissionsState

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun PermissionsScreen(
    permissionStates: MultiplePermissionsState,
    onAllPermissionsGranted: () -> Unit,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PermissionsViewModel = viewModel()
) {
    val permissionsUiState: PermissionsUiState by viewModel.permissionsUiState.collectAsState()
    
    LaunchedEffect(permissionsUiState) {
        if (permissionsUiState is PermissionsUiState.AllPermissionsGranted) {
            onAllPermissionsGranted()
        }
    }

    LaunchedEffect(permissionStates) {
        viewModel.updatePermissionStates(permissionStates)
    }

    if (permissionsUiState is PermissionsUiState.PermissionsNeeded) {
        val permissionEnum =
            (permissionsUiState as PermissionsUiState.PermissionsNeeded).currentPermission

        val currentPermissionStates by rememberUpdatedState(permissionStates)
        PermissionTemplate(
            modifier = modifier.fillMaxSize(),
            permissionEnum = permissionEnum,
            onDismissPermission = { viewModel.updatePermissionStates(currentPermissionStates) },
            onOpenAppSettings = onOpenAppSettings
        )
    }
}
