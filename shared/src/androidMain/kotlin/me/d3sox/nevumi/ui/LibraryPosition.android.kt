package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

@Composable
internal actual fun OnLibraryStopped(onStop: () -> Unit) = LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onStop() }
