package dev.arcshell.standalone

import android.view.Surface

object XboxVulkanBridge {
    init { System.loadLibrary("arcshell_xemu") }

    @JvmStatic external fun nativeCreate(surface: Surface, corePath: String, systemPath: String, gamePath: String, frameGeneration: Boolean, forceDoublePresent: Boolean, displayRefreshRate: Float, frameGenerationPreset: Int, frameGenerationFlowScale: Float): Long
    @JvmStatic external fun nativeSetFrameGeneration(handle: Long, enabled: Boolean, forceDoublePresent: Boolean)
    @JvmStatic external fun nativePause(handle: Long, paused: Boolean)
    @JvmStatic external fun nativeResize(handle: Long, width: Int, height: Int)
    @JvmStatic external fun nativeButton(handle: Long, id: Int, down: Boolean)
    @JvmStatic external fun nativeAxis(handle: Long, index: Int, x: Float, y: Float)
    @JvmStatic external fun nativeStatus(handle: Long): String
    @JvmStatic external fun nativeDestroy(handle: Long)
}
