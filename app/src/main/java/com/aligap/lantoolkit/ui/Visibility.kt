package com.aligap.lantoolkit.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * True while the app itself is in the foreground (process lifecycle). Unlike the screen's own lifecycle owner this is not
 * affected by dialog windows, so loops gated on it keep running while an in-app dialog is open but stop when the app is backgrounded.
 */
@Composable
fun rememberAppInForeground(): State<Boolean> {
    val state = remember { mutableStateOf(androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(Unit) {
        val owner = androidx.lifecycle.ProcessLifecycleOwner.get()
        val obs = LifecycleEventObserver { _, _ -> state.value = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    return state
}
