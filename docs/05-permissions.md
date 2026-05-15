# Permission Handling

## The problem

Android permissions are simple in theory and a swamp in practice. You don't just ask once — you have to handle: permanently-denied state, "show rationale" state, optional vs required permissions, the SDK 33 split where storage perms became media-typed, and the recomposition gate so the UI flips back to the app the instant the last permission lands. Pile that into a Compose-first single-Activity app and you want a queue, not a switch statement.

Popp solves it with three layers:

1. **Activity gate** — the entire main UI is hidden behind `allPermissionsGranted`. Until then you only see the permission flow.
2. **Sealed enum** of permissions that owns its own UI strings, icon, optionality, and `Manifest.permission.*` mapping.
3. **One-at-a-time queue** — `PermissionsViewModel` exposes a `StateFlow<PermissionsUiState>` that walks through each ungranted permission in order, so users always see one screen with one ask.

Library: [Accompanist Permissions](https://google.github.io/accompanist/permissions/) (`com.google.accompanist:permissions`). Wraps `rememberLauncherForActivityResult` with Compose-friendly state so `MultiplePermissionsState` and `PermissionState` recompose on grant.

## Manifest declarations

Required perms declared with the proper SDK split. `READ_EXTERNAL_STORAGE` is capped at SDK 32, since 33+ uses the media-typed perms instead.

```xml
<uses-feature android:name="android.hardware.camera" android:required="false"/>
<uses-permission android:name="android.permission.CAMERA"/>
<uses-permission android:name="android.permission.RECORD_AUDIO"/>

<!-- Android 13+ -->
<uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
<uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />

<!-- Android 12 and below -->
<uses-permission
    android:name="android.permission.READ_EXTERNAL_STORAGE"
    android:maxSdkVersion="32" />
```

`android.hardware.camera` is `required="false"` so the app installs on Chrome OS / tablets without back camera. Runtime check still happens, but Play won't filter the listing.

## Activity gate

The full main UI is composed only after all required perms are granted. Adding a new runtime permission means updating *both* this `buildList` and the manifest — those two lists must stay in sync.

```kotlin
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

val permissionStates = rememberMultiplePermissionsState(permissions = requiredPermissions)

if (permissionStates.allPermissionsGranted) {
    MainContent()
} else {
    PermissionsScreen(
        permissionStates = permissionStates,
        onAllPermissionsGranted = { /* recomposition shows MainContent */ },
        onOpenAppSettings = { openAppSettings() }
    )
}
```

Because the gate is a plain `if`, granting the last permission triggers a recomposition that drops `PermissionsScreen` and mounts `MainContent` — no manual navigation, no flag-flipping.

## Sealed enum: each permission owns its UI

`PermissionEnum` collapses "what's the manifest string", "what's the icon", "what title do I show", "is this allowed to be skipped" into one type. Adding a new permission means a new enum branch + string resources, nothing else.

```kotlin
enum class PermissionEnum : PermissionInfoProvider {
    CAMERA {
        override fun getPermission() = Manifest.permission.CAMERA
        override fun isOptional() = false
        override fun getImageVector() = Icons.Outlined.CameraAlt
        override fun getPermissionTitleResId() = R.string.camera_permission_screen_title
        override fun getPermissionBodyTextResId() = R.string.camera_permission_required_rationale
        override fun getRationaleBodyTextResId() = R.string.camera_permission_declined_rationale
        // ...
    },
    RECORD_AUDIO {
        override fun isOptional() = true            // user can skip; app still works (silent video)
        override fun getRationaleBodyTextResId(): Int? = null
        // ...
    },
    READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_EXTERNAL_STORAGE { /* ... */ };

    companion object {
        fun fromString(permission: String): PermissionEnum =
            entries.firstOrNull { it.getPermission() == permission }
                ?: throw IllegalArgumentException("Unknown permission: $permission")

        fun getRequiredPermissions(): List<PermissionEnum> = buildList {
            add(CAMERA); add(RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(READ_MEDIA_IMAGES); add(READ_MEDIA_VIDEO)
            } else {
                add(READ_EXTERNAL_STORAGE)
            }
        }
    }
}
```

Note: the SDK split lives in *two* places (here and `MainActivity`). They mirror each other. `getRequiredPermissions()` is the source of truth for the queue; the activity list is the source of truth for what Accompanist subscribes to.

## ViewModel queue

The ViewModel keeps a `MutableStateFlow<List<PermissionEnum>>` and maps it into a `PermissionsUiState` showing the first pending permission, or `AllPermissionsGranted` when empty.

```kotlin
@HiltViewModel
class PermissionsViewModel @Inject constructor() : ViewModel() {
    private var permissionQueue = MutableStateFlow(PermissionEnum.getRequiredPermissions())

    val permissionsUiState: StateFlow<PermissionsUiState> =
        permissionQueue.map { it.toUiState() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), permissionQueue.value.toUiState())

    private fun List<PermissionEnum>.toUiState(): PermissionsUiState =
        if (isEmpty()) PermissionsUiState.AllPermissionsGranted
        else PermissionsUiState.PermissionsNeeded(first())

    fun updatePermissionStates(multiplePermissionsState: MultiplePermissionsState) {
        permissionQueue.update { getRequestablePermissions(multiplePermissionsState) }
    }
}
```

The filter that decides what stays in the queue:

```kotlin
fun getRequestablePermissions(permissionStates: MultiplePermissionsState): List<PermissionEnum> =
    buildList {
        permissionStates.permissions.forEach { permissionState ->
            val permission = PermissionEnum.fromString(permissionState.permission)
            if (!permissionState.status.isGranted) {
                // Optional perm + user already saw the system prompt and declined → drop it.
                // Required perm OR first-time ask → keep it in the queue.
                if (!permission.isOptional() || !permissionState.status.shouldShowRationale) {
                    add(permission)
                }
            }
        }
    }
```

This is the heart of the optional-permission UX: once `RECORD_AUDIO` was declined and `shouldShowRationale` flips true, it gets dropped from the queue and the user moves on. Required permissions stay until granted.

## Per-permission screen

`PermissionTemplate` wires one `PermissionEnum` into an Accompanist `rememberPermissionState`. It picks body text and CTA based on whether the user needs to be sent to system Settings (when the OS is no longer willing to show the dialog).

```kotlin
val permissionState = rememberPermissionState(permissionEnum.getPermission())

LaunchedEffect(permissionState.status) {
    if (permissionState.status.isGranted ||
        (permissionState.status.shouldShowRationale && permissionEnum.isOptional())
    ) {
        onDismissPermission()   // pop from queue → show next
    }
}

PermissionTemplate(
    onRequestPermission = {
        if (permissionState.status.shouldShowRationale) {
            onOpenAppSettings()                     // user denied; only Settings can grant now
        } else {
            permissionState.launchPermissionRequest()   // first ask → native dialog
        }
    },
    bodyText = if (!permissionState.status.shouldShowRationale || permissionEnum.isOptional())
        stringResource(permissionEnum.getPermissionBodyTextResId())
    else
        stringResource(permissionEnum.getRationaleBodyTextResId()!!),
    requestButtonText = if (!permissionState.status.shouldShowRationale || permissionEnum.isOptional())
        stringResource(R.string.request_permission)
    else
        stringResource(R.string.navigate_to_settings)
)
```

## Settings deep-link fallback

When `shouldShowRationale` returns true on a *required* perm, the OS won't show the system dialog again. Only escape hatch: app details settings.

```kotlin
private fun openAppSettings() {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", packageName, null)
    }
    startActivity(intent)
}
```

When the user comes back, lifecycle resume re-runs `rememberMultiplePermissionsState` and the queue rebuilds — granted perms drop, the screen advances or unmounts.

## End-to-end flow

1. Activity composes, builds permission list, subscribes via `rememberMultiplePermissionsState`.
2. Gate sees `!allPermissionsGranted` → mounts `PermissionsScreen`.
3. `PermissionsScreen` `LaunchedEffect(permissionStates)` calls `viewModel.updatePermissionStates`.
4. ViewModel filters → emits `PermissionsNeeded(first ungranted enum)`.
5. `PermissionTemplate` shows that enum's title/body/icon, hooks `rememberPermissionState`.
6. User taps → either native dialog (`launchPermissionRequest`) or Settings deep-link.
7. On result, `permissionState.status` recomposes → `LaunchedEffect` calls `onDismissPermission` → ViewModel re-filters → next perm or `AllPermissionsGranted`.
8. `MultiplePermissionsState.allPermissionsGranted` flips true → activity gate drops `PermissionsScreen`, mounts `MainContent`.

## Gotchas worth knowing

- **Two SDK-split lists.** `MainActivity.requiredPermissions` and `PermissionEnum.getRequiredPermissions()` both branch on TIRAMISU. If you add a new SDK-gated perm, edit both.
- **Manifest must include all of them.** Runtime requesting a perm that isn't declared in the manifest fails silently (returns "denied" forever). Update manifest + `MainActivity` + `PermissionEnum` together.
- **Optional perms drop on first decline.** The filter excludes optional perms once `shouldShowRationale` becomes true. Don't rely on the queue to nag — design optional features to gracefully degrade (e.g. silent video if mic denied).
- **`shouldShowRationale` semantics.** True after one user-denial that wasn't permanent; false after a permanent "Don't ask again" or before the first ask. This is why the body/CTA logic checks both `shouldShowRationale` and `isOptional`.
- **Accompanist is `@OptIn(ExperimentalPermissionsApi)`.** Stable enough to use; just be ready to migrate when the equivalent ships in androidx.activity-compose.
- **`fromString` throws.** If a permission string slips into the request list without a corresponding enum, it crashes. Manifest-side and enum-side must stay synchronized.

## Future blog angle

> *"From `requestPermissions()` to a proper queue: structuring Compose permission flow with a sealed enum, a `MultiplePermissionsState` filter, and a one-screen-at-a-time UX that auto-advances on grant."*
