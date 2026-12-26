package com.resomi.chareditor.ui.editor

/**
 * Ephemeral scanned-handwriting reference underlay settings (auto-fetched from
 * `arthurhsu/calligraphy/assets/{firstHex}/{CODE}.png` or overridden with a local photo in
 * `filesDir/underlays/`). Never serialized into character JSON.
 */
data class UnderlayConfig(
    val enabled: Boolean = true,
    val opacity: Float = DEFAULT_OPACITY,
    val scale: Float = DEFAULT_SCALE,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val photoPath: String? = null,
    val photoVersion: Long = 0L,
    val isLoadingScan: Boolean = false,
    val isAutoTracing: Boolean = false,
    val loadErrorMessage: String? = null,
    val loadErrorVersion: Long = 0L,
) {
    val isEffectivelyActive: Boolean
        get() = enabled && photoPath != null

    fun clamped(): UnderlayConfig =
        copy(
            opacity = if (opacity.isFinite()) opacity.coerceIn(MIN_OPACITY, MAX_OPACITY) else DEFAULT_OPACITY,
            scale = if (scale.isFinite()) scale.coerceIn(MIN_SCALE, MAX_SCALE) else DEFAULT_SCALE,
            offsetX = if (offsetX.isFinite()) offsetX.coerceIn(-MAX_OFFSET, MAX_OFFSET) else 0f,
            offsetY = if (offsetY.isFinite()) offsetY.coerceIn(-MAX_OFFSET, MAX_OFFSET) else 0f,
        )

    companion object {
        const val MIN_OPACITY: Float = 0.05f
        const val MAX_OPACITY: Float = 0.90f
        const val DEFAULT_OPACITY: Float = 0.35f
        const val MIN_SCALE: Float = 0.25f
        const val MAX_SCALE: Float = 2.00f
        const val DEFAULT_SCALE: Float = 1.00f
        const val MAX_OFFSET: Float = 256f
    }
}

data class UnderlayCallbacks(
    val onUpdateUnderlay: ((UnderlayConfig) -> UnderlayConfig) -> Unit = {},
    val onReloadScanClick: () -> Unit = {},
    val onPickPhotoClick: () -> Unit = {},
    val onClearPhoto: () -> Unit = {},
    val onAutoTraceClick: () -> Unit = {},
)
