package com.debanshu777.popp.di.qualifiers

import javax.inject.Qualifier

/**
 * Qualifiers for injecting a specific `CoroutineDispatcher` via Hilt instead of referring to
 * `Dispatchers.IO` / `Dispatchers.Default` directly. Lets tests swap in
 * `UnconfinedTestDispatcher` (or any test dispatcher) without touching production code.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DefaultDispatcher
