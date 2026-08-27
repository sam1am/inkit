package com.inksdk.ink

import android.util.Log

/**
 * Picks the best [InkController] for this device.
 *
 *  1. Bigme or XRZ-compatible firmware → [BigmeInkController]
 *     (`com.xrz.HandwrittenClient` daemon path).
 *  2. Otherwise → [OnyxInkController], which fails cleanly on non-Onyx devices.
 *
 * The decision is finalised inside [InkController.attach]: each candidate
 * either succeeds or returns false. The host should fall back to its
 * MotionEvent + Canvas path when [InkController.isActive] is false post-attach.
 */
object InkControllerFactory {

    fun create(): InkController {
        val bigmeReason = BigmeInkController.detectionReason()
        return if (bigmeReason != null) {
            Log.i(TAG, "Bigme/XRZ backend selected: $bigmeReason")
            BigmeInkController().also {
                Log.i(TAG, "BigmeInkController instantiated")
            }
        } else {
            Log.i(TAG, "Bigme/XRZ backend unavailable; trying Onyx controller")
            OnyxInkController()
        }
    }

    fun createNoop(): InkController = NoopInkController

    /** True iff this is a Bigme device or exposes the compatible XRZ API. */
    fun isBigmeDevice(): Boolean = BigmeInkController.isBigmeDevice()

    private const val TAG = "InkControllerFactory"
}
