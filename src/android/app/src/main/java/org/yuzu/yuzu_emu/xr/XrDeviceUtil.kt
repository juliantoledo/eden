// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

package org.yuzu.yuzu_emu.xr

import android.content.Context

object XrDeviceUtil {
    private const val FEATURE_XR_API_SPATIAL = "android.software.xr.api.spatial"
    private const val FEATURE_XR_API_OPENXR = "android.software.xr.api.openxr"

    fun hasSpatialApi(context: Context): Boolean =
        context.packageManager.hasSystemFeature(FEATURE_XR_API_SPATIAL)

    fun isAndroidXr(context: Context): Boolean =
        hasSpatialApi(context) || context.packageManager.hasSystemFeature(FEATURE_XR_API_OPENXR)
}
