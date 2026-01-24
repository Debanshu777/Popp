package com.debanshu777.popp.ui.features.permissions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.MultiplePermissionsState
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.shouldShowRationale
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalPermissionsApi::class)
@HiltViewModel
class PermissionsViewModel @Inject constructor() : ViewModel() {
    private var permissionQueue = MutableStateFlow(PermissionEnum.getRequiredPermissions())
    
    val permissionsUiState: StateFlow<PermissionsUiState> =
        permissionQueue.map { permissionQueue ->
            permissionQueue.toUiState()
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            initialValue = permissionQueue.value.toUiState()
        )
    
    private fun List<PermissionEnum>.toUiState(): PermissionsUiState = if (isEmpty()) {
        PermissionsUiState.AllPermissionsGranted
    } else {
        PermissionsUiState.PermissionsNeeded(first())
    }

    fun updatePermissionStates(multiplePermissionsState: MultiplePermissionsState) {
        permissionQueue.update {
            getRequestablePermissions(multiplePermissionsState)
        }
    }
}

@OptIn(ExperimentalPermissionsApi::class)
fun getRequestablePermissions(permissionStates: MultiplePermissionsState): List<PermissionEnum> =
    buildList {
        permissionStates.permissions.forEach { permissionState ->
            val permission = PermissionEnum.fromString(permissionState.permission)
            if (!permissionState.status.isGranted) {
                if (!permission.isOptional() || !permissionState.status.shouldShowRationale) {
                    add(permission)
                }
            }
        }
    }
