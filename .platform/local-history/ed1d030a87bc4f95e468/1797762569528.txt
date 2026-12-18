package dev.ide.android

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class AdConsentManager(context: Context) {
    var privacyOptionsRequired by mutableStateOf(false)
        private set

    val canRequestAds: Boolean = false

    fun gather(activity: Activity, onResolved: () -> Unit) {
        onResolved()
    }

    fun showPrivacyOptions(activity: Activity) {}
}
