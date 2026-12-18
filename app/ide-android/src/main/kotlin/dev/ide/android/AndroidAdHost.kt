package dev.ide.android

import android.app.Activity
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.ide.ui.backend.AdHost
import dev.ide.ui.backend.AdPlacement

internal fun warmWebViewCheck() {}

internal object UserPresence {
    @Volatile
    var lastTouchMs: Long = SystemClock.elapsedRealtime()
        private set

    fun touched() {
        lastTouchMs = SystemClock.elapsedRealtime()
    }
}

class AndroidAdHost(
    private val privacyOptionsRequiredProvider: () -> Boolean = { false },
    private val onShowPrivacyOptions: () -> Unit = {},
    private val activityProvider: () -> Activity? = { null },
    override val installStamp: String? = null,
) : AdHost {
    override val available: Boolean = false

    override val privacyOptionsRequired: Boolean get() = false

    override fun showPrivacyOptions() {}

    override val adInspectorAvailable: Boolean get() = false

    override fun openAdInspector() {}

    override val interstitialFailureDetail: String? get() = null

    override var interstitialShowing: Boolean = false
        private set

    override val lowMemoryDevice: Boolean get() = false

    override fun preloadInterstitial() {}

    override val interstitialState: String get() = "disabled"

    override fun showInterstitial(): Boolean = false

    override val rewardedAvailable: Boolean get() = false

    override fun showRewarded(userId: String, onResult: (earned: Boolean) -> Unit) {
        onResult(false)
    }

    fun start() {}

    fun close() {}

    @Composable
    override fun NativeAd(placement: AdPlacement, modifier: Modifier) {}

    @Composable
    override fun BannerAd(placement: AdPlacement, modifier: Modifier) {}
}
