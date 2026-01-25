package com.debanshu777.popp.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface NavigableScreen : NavKey {
    @Serializable
    data object Camera : NavigableScreen
    @Serializable
    data object Gallery : NavigableScreen
}