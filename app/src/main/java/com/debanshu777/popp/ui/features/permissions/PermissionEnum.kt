package com.debanshu777.popp.ui.features.permissions

import android.Manifest
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import com.debanshu777.popp.R

sealed interface PermissionInfoProvider {
    @Composable
    fun getPainter(): Painter {
        val iconResId = getDrawableResId()
        val iconVector = getImageVector()
        require((iconResId == null).xor(iconVector == null)) {
            "UI Item should have exactly one of iconResId or iconVector set."
        }
        return iconResId?.let { painterResource(it) }
            ?: iconVector?.let {
                rememberVectorPainter(
                    it
                )
            }!!
    }

    fun getPermission(): String

    fun isOptional(): Boolean

    fun getTestTag(): String

    @DrawableRes
    fun getDrawableResId(): Int?

    fun getImageVector(): ImageVector?

    @StringRes
    fun getPermissionTitleResId(): Int

    @StringRes
    fun getPermissionBodyTextResId(): Int

    @StringRes
    fun getRationaleBodyTextResId(): Int?

    @StringRes
    fun getIconAccessibilityTextResId(): Int
}

enum class PermissionEnum : PermissionInfoProvider {

    CAMERA {
        override fun getPermission(): String = Manifest.permission.CAMERA

        override fun isOptional(): Boolean = false

        override fun getTestTag(): String = "camera_permission_button"

        override fun getDrawableResId(): Int? = null

        override fun getImageVector(): ImageVector = Icons.Outlined.CameraAlt

        override fun getPermissionTitleResId(): Int = R.string.camera_permission_screen_title

        override fun getPermissionBodyTextResId(): Int =
            R.string.camera_permission_required_rationale

        override fun getRationaleBodyTextResId(): Int =
            R.string.camera_permission_declined_rationale

        override fun getIconAccessibilityTextResId(): Int =
            R.string.camera_permission_accessibility_text
    },

    RECORD_AUDIO {
        override fun getPermission(): String = Manifest.permission.RECORD_AUDIO

        override fun isOptional(): Boolean = true

        override fun getTestTag(): String = "record_audio_permission_button"

        override fun getDrawableResId(): Int? = null

        override fun getImageVector(): ImageVector = Icons.Outlined.Mic

        override fun getPermissionTitleResId(): Int = R.string.microphone_permission_screen_title

        override fun getPermissionBodyTextResId(): Int =
            R.string.microphone_permission_required_rationale

        override fun getRationaleBodyTextResId(): Int? = null

        override fun getIconAccessibilityTextResId(): Int =
            R.string.microphone_permission_accessibility_text
    },

    READ_MEDIA_IMAGES {
        override fun getPermission(): String = Manifest.permission.READ_MEDIA_IMAGES

        override fun isOptional(): Boolean = false

        override fun getTestTag(): String = "read_media_images_permission_button"

        override fun getDrawableResId(): Int? = null

        override fun getImageVector(): ImageVector = Icons.Outlined.PhotoLibrary

        override fun getPermissionTitleResId(): Int = R.string.read_media_images_permission_screen_title

        override fun getPermissionBodyTextResId(): Int =
            R.string.read_media_images_permission_required_rationale

        override fun getRationaleBodyTextResId(): Int =
            R.string.read_media_images_permission_declined_rationale

        override fun getIconAccessibilityTextResId(): Int =
            R.string.read_media_images_permission_accessibility_text
    },

    READ_MEDIA_VIDEO {
        override fun getPermission(): String = Manifest.permission.READ_MEDIA_VIDEO

        override fun isOptional(): Boolean = false

        override fun getTestTag(): String = "read_media_video_permission_button"

        override fun getDrawableResId(): Int? = null

        override fun getImageVector(): ImageVector = Icons.Outlined.PhotoLibrary

        override fun getPermissionTitleResId(): Int = R.string.read_media_video_permission_screen_title

        override fun getPermissionBodyTextResId(): Int =
            R.string.read_media_video_permission_required_rationale

        override fun getRationaleBodyTextResId(): Int =
            R.string.read_media_video_permission_declined_rationale

        override fun getIconAccessibilityTextResId(): Int =
            R.string.read_media_video_permission_accessibility_text
    },

    READ_EXTERNAL_STORAGE {
        override fun getPermission(): String = Manifest.permission.READ_EXTERNAL_STORAGE

        override fun isOptional(): Boolean = false

        override fun getTestTag(): String = "read_external_storage_permission_button"

        override fun getDrawableResId(): Int? = null

        override fun getImageVector(): ImageVector = Icons.Outlined.CreateNewFolder

        override fun getPermissionTitleResId(): Int = R.string.read_external_storage_permission_screen_title

        override fun getPermissionBodyTextResId(): Int =
            R.string.read_external_storage_permission_required_rationale

        override fun getRationaleBodyTextResId(): Int =
            R.string.read_external_storage_permission_declined_rationale

        override fun getIconAccessibilityTextResId(): Int =
            R.string.read_external_storage_permission_accessibility_text
    };

    companion object {
        fun fromString(permission: String): PermissionEnum =
            entries.firstOrNull { it.getPermission() == permission }
                ?: throw IllegalArgumentException("Unknown permission: $permission")
        
        fun getRequiredPermissions(): List<PermissionEnum> {
            val permissions = mutableListOf<PermissionEnum>().apply {
                add(CAMERA)
                add(RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(READ_MEDIA_IMAGES)
                    add(READ_MEDIA_VIDEO)
                } else {
                    add(READ_EXTERNAL_STORAGE)
                }
            }
            return permissions
        }
    }
}
