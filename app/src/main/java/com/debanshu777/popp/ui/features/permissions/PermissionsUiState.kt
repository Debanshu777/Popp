package com.debanshu777.popp.ui.features.permissions

sealed interface PermissionsUiState {
    data class PermissionsNeeded(val currentPermission: PermissionEnum) : PermissionsUiState
    object AllPermissionsGranted : PermissionsUiState
}
