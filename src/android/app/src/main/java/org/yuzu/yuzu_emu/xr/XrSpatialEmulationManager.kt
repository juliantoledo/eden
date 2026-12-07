// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

package org.yuzu.yuzu_emu.xr

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.FloatSize3d
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.EntityMoveListener
import androidx.xr.scenecore.ExperimentalSurfaceEntityPixelDimensionsApi
import androidx.xr.scenecore.MovableComponent
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.ResizableComponent
import androidx.xr.scenecore.ResizeEvent
import androidx.xr.scenecore.SpatialCapability
import androidx.xr.scenecore.SpatialEnvironment
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
import java.util.Locale
import java.util.function.Consumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.yuzu.yuzu_emu.NativeLibrary
import org.yuzu.yuzu_emu.R
import org.yuzu.yuzu_emu.activities.EmulationActivity
import org.yuzu.yuzu_emu.features.settings.model.BooleanSetting
import org.yuzu.yuzu_emu.utils.Log
import org.yuzu.yuzu_emu.utils.NativeConfig

/**
 * Manages native Android XR spatial presentation for Eden:
 * - Full Space cinema 16:9 game screen via Jetpack XR [SurfaceEntity] (MONO 2D or SIDE_BY_SIDE 3D)
 * - Floating interactive XR control dock via [PanelEntity] with live FPS/speed, Stereo 3D controls,
 *   Theater/Cinema/Compact layout presets, Passthrough room dimmer, and expandable Tools tray
 * - Auto-surfacing [MainPanelEntity] for loading screens, in-game menus, Quick Settings, and dialogs
 * - Smooth transitions between Full Space (3D spatial) and Home Space (2D window)
 */
class XrSpatialEmulationManager(private val activity: EmulationActivity) {

    private var session: Session? = null
    private var xrRootEntity: Entity? = null
    private var screenSurfaceEntity: SurfaceEntity? = null
    private var dockPanelEntity: PanelEntity? = null

    private var primaryControlBar: LinearLayout? = null
    private var stereoTuningBar: LinearLayout? = null
    private var toolsTray: LinearLayout? = null
    private var collapsedPill: Button? = null
    private var stereoToggleButton: Button? = null
    private var sepLabel: TextView? = null
    private var convLabel: TextView? = null
    private var pauseButton: Button? = null
    private var layoutButton: Button? = null
    private var dimmerButton: Button? = null
    private var dockedButton: Button? = null
    private var swapEyesButton: Button? = null
    private var fpsLabel: TextView? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var fpsUpdater: Runnable? = null
    private var idleDimRunnable: Runnable? = null

    private var currentScreenWidthM: Float = THEATER_SCREEN_SIZE_M.width
    private var currentDockWidthM: Float = THEATER_DOCK_SIZE_M.width
    private var toolsTrayVisible = false
    private var stripCollapsed = false
    private var perGameProfileApplied = false
    private var currentTitleIdHex: String? = null
    private var activeStereoPresetBadge: Boolean = false

    private enum class SpaceTarget {
        NONE,
        FULL,
        HOME
    }

    private var emulationStarted = false
    private var menuVisible = false
    private val activeDialogs = mutableSetOf<DialogFragment>()
    private var pendingSpaceTarget = SpaceTarget.NONE

    private val dialogLifecycleCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentStarted(fm: FragmentManager, f: Fragment) {
            if (f is DialogFragment) {
                activeDialogs.add(f)
                Log.info("[XrSpatial] Dialog started (${f.javaClass.simpleName}), count=${activeDialogs.size}")
                if (isSpatialModeActive) {
                    updateMainPanelVisibility()
                }
            }
        }

        override fun onFragmentStopped(fm: FragmentManager, f: Fragment) {
            if (f is DialogFragment && activeDialogs.remove(f)) {
                Log.info("[XrSpatial] Dialog stopped (${f.javaClass.simpleName}), count=${activeDialogs.size}")
                if (isSpatialModeActive) {
                    updateMainPanelVisibility()
                }
            }
        }

        override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
            if (f is DialogFragment && activeDialogs.remove(f)) {
                if (isSpatialModeActive) {
                    updateMainPanelVisibility()
                }
            }
        }
    }

    @Volatile
    var isSpatialModeActive: Boolean = false
        private set

    private val capabilitiesListener = Consumer<Set<SpatialCapability>> { _ ->
        activity.runOnUiThread {
            evaluateSpatialState()
        }
    }

    private val boundsChangedListener = Consumer<FloatSize3d> { bounds ->
        activity.runOnUiThread {
            Log.info("[XrSpatial] ActivitySpace bounds changed: ${bounds.width}x${bounds.height}x${bounds.depth}")
            evaluateSpatialState()
        }
    }

    private fun isFullSpaceReady(xrSession: Session): Boolean {
        val caps = xrSession.scene.spatialCapabilities
        val hasCaps = caps.contains(SpatialCapability.SPATIAL_3D_CONTENT) &&
            caps.contains(SpatialCapability.SPATIAL_UI)
        val bounds = xrSession.scene.activitySpace.bounds
        return hasCaps && bounds.width.isInfinite() && bounds.height.isInfinite()
    }

    private fun evaluateSpatialState() {
        val xrSession = session ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val fullSpaceReady = isFullSpaceReady(xrSession)
        Log.info(
            "[XrSpatial] evaluateSpatialState: fullSpaceReady=$fullSpaceReady, " +
                "active=$isSpatialModeActive, pending=$pendingSpaceTarget, " +
                "pref=${XrPreferences.xrSpatialMode}"
        )
        if (fullSpaceReady) {
            if (pendingSpaceTarget == SpaceTarget.HOME) {
                return
            }
            pendingSpaceTarget = SpaceTarget.NONE
            XrPreferences.xrSpatialMode = true
            if (!isSpatialModeActive) {
                activateSpatialEntities()
            }
        } else {
            if (pendingSpaceTarget == SpaceTarget.FULL) {
                return
            }
            pendingSpaceTarget = SpaceTarget.NONE
            XrPreferences.xrSpatialMode = false
            if (isSpatialModeActive) {
                deactivateSpatialEntities()
            }
        }
    }

    fun initialize() {
        if (!XrDeviceUtil.hasSpatialApi(activity)) return
        applyInitialXrDefaults()
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(
            dialogLifecycleCallbacks,
            true
        )
        activity.lifecycleScope.launch {
            try {
                when (
                    val result = Session.create(
                        context = activity,
                        coroutineContext = Dispatchers.Main,
                        lifecycleOwner = activity
                    )
                ) {
                    is SessionCreateSuccess -> {
                        if (activity.isFinishing || activity.isDestroyed) return@launch
                        val xrSession = result.session
                        session = xrSession
                        xrSession.scene.addSpatialCapabilitiesChangedListener(capabilitiesListener)
                        xrSession.scene.activitySpace.addBoundsChangedListener(boundsChangedListener)
                        xrSession.scene.setSpaceChangedListener { event ->
                            activity.runOnUiThread {
                                xrRootEntity?.setPose(event.recommendedPose)
                                xrRootEntity?.setScale(event.recommendedScale)
                            }
                        }
                        Log.info("[XrSpatial] Jetpack XR Session initialized")
                        activity.onXrSpatialStateChanged(isSpatialModeActive)
                        if (XrPreferences.xrSpatialMode) {
                            requestSpatialMode()
                        } else if (isFullSpaceReady(xrSession)) {
                            exitSpatialMode()
                        }
                    }

                    else -> {
                        Log.warning("[XrSpatial] Failed to create XR Session: $result")
                    }
                }
            } catch (t: Throwable) {
                Log.warning("[XrSpatial] Jetpack XR unavailable: ${t.message}")
                session = null
            }
        }
    }

    fun isAvailable(): Boolean = session != null

    fun requestSpatialMode() {
        val xrSession = session ?: return
        XrPreferences.xrSpatialMode = true
        pendingSpaceTarget = SpaceTarget.FULL
        try {
            if (isFullSpaceReady(xrSession)) {
                pendingSpaceTarget = SpaceTarget.NONE
                if (!isSpatialModeActive) {
                    activateSpatialEntities()
                }
            } else {
                xrSession.scene.requestFullSpace()
            }
        } catch (t: Throwable) {
            pendingSpaceTarget = SpaceTarget.NONE
            Log.error("[XrSpatial] Failed to enter Full Space: ${t.message}")
        }
    }

    fun exitSpatialMode() {
        XrPreferences.xrSpatialMode = false
        pendingSpaceTarget = SpaceTarget.HOME
        deactivateSpatialEntities()
        try {
            val xrSession = session
            if (xrSession != null && isFullSpaceReady(xrSession)) {
                xrSession.scene.requestHomeSpace()
            } else {
                pendingSpaceTarget = SpaceTarget.NONE
            }
        } catch (t: Throwable) {
            pendingSpaceTarget = SpaceTarget.NONE
            Log.warning("[XrSpatial] Failed to request Home Space: ${t.message}")
        }
    }

    fun toggleSpatialMode() {
        if (isSpatialModeActive) {
            exitSpatialMode()
        } else {
            requestSpatialMode()
        }
    }

    fun onGameSelected(titleIdHex: String?) {
        val normalized = titleIdHex?.uppercase(Locale.US)?.takeIf { it.isNotBlank() && it != "0000000000000000" }
        if (normalized != currentTitleIdHex) {
            currentTitleIdHex = normalized
            perGameProfileApplied = false
        }
        if (emulationStarted) {
            applyPerGameStereoProfile()
        }
    }

    fun onEmulationStarted() {
        emulationStarted = true
        applyPerGameStereoProfile()
        if (isSpatialModeActive) {
            updateMainPanelVisibility()
            updateStereoControlsUi()
        }
    }

    fun onEmulationStopped() {
        emulationStarted = false
        perGameProfileApplied = false
        NativeLibrary.setStereoConfig(false, 0.03f, 1.0f, 0.0f, false)
        if (isSpatialModeActive) {
            updateMainPanelVisibility()
        }
    }

    fun onMenuVisibilityChanged(visible: Boolean) {
        menuVisible = visible
        if (isSpatialModeActive) {
            updateMainPanelVisibility()
        }
    }

    fun getPrimarySurface(): Surface? =
        if (isSpatialModeActive) screenSurfaceEntity?.getSurface() else null

    fun onDestroy() {
        runCatching {
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(
                dialogLifecycleCallbacks
            )
        }
        activeDialogs.clear()
        try {
            session?.scene?.removeSpatialCapabilitiesChangedListener(capabilitiesListener)
            session?.scene?.activitySpace?.removeBoundsChangedListener(boundsChangedListener)
            session?.scene?.clearSpaceChangedListener()
        } catch (_: Throwable) {
        }
        deactivateSpatialEntities()
        session = null
    }

    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    private fun activateSpatialEntities() {
        val xrSession = session ?: return
        if (isSpatialModeActive) return

        Log.info("[XrSpatial] Activating Eden XR spatial cinema screen + control dock")
        isSpatialModeActive = true
        pendingSpaceTarget = SpaceTarget.NONE

        val mainPanelPose = runCatching { xrSession.scene.mainPanelEntity.getPose() }
            .getOrDefault(Pose.Identity)
        val rootEntity = Entity.create(
            session = xrSession,
            name = "EdenXrRoot",
            pose = mainPanelPose,
            parent = xrSession.scene.activitySpace
        )
        xrRootEntity = rootEntity
        runCatching { xrSession.scene.keyEntity = rootEntity }

        // Apply per-game stereo state if available, otherwise global XR preference.
        val stereoEnabled = resolveStereoEnabledForCurrentGame()
        val stereoMode = if (stereoEnabled) {
            SurfaceEntity.StereoMode.SIDE_BY_SIDE
        } else {
            SurfaceEntity.StereoMode.MONO
        }
        val (initialScreenPose, initialScreenWidth) = resolveInitialScreenLayout()
        currentScreenWidthM = initialScreenWidth
        val initialScreenSize = FloatSize2d(initialScreenWidth, initialScreenWidth / SCREEN_ASPECT_RATIO)
        val screenPixels = computeScreenPixelDimensions(stereoEnabled, currentScreenWidthM)

        val screenEntity = try {
            SurfaceEntity.create(
                session = xrSession,
                pose = initialScreenPose,
                shape = SurfaceEntity.Shape.Quad(initialScreenSize),
                stereoMode = stereoMode,
                superSampling = SurfaceEntity.SuperSampling.PENTAGON,
                parent = rootEntity
            ).apply {
                setSurfacePixelDimensions(screenPixels)
                edgeFeatheringParams = SurfaceEntity.EdgeFeatheringParams.RectangleFeather(
                    EDGE_FEATHER_LR,
                    EDGE_FEATHER_TB
                )
            }
        } catch (t: Throwable) {
            Log.error("[XrSpatial] Failed to create screen SurfaceEntity: ${t.message}")
            isSpatialModeActive = false
            rootEntity.parent = null
            xrRootEntity = null
            return
        }
        screenSurfaceEntity = screenEntity
        Log.info(
            "[XrSpatial] Screen SurfaceEntity created: size=${initialScreenSize.width}x${initialScreenSize.height}m, " +
                "pixels=${screenPixels.width}x${screenPixels.height}, stereo=$stereoMode"
        )
        attachScreenEntityComponents(xrSession, screenEntity, initialScreenSize)

        // Create floating XR Control Dock PanelEntity (tight single-row bar by default; expands dynamically)
        val (initialDockPose, initialDockWidth) = resolveInitialDockLayout()
        currentDockWidthM = initialDockWidth
        val dockView = createControlDockView(activity)
        try {
            val dockEntity = PanelEntity.create(
                session = xrSession,
                view = dockView,
                pixelDimensions = IntSize2d(DOCK_WIDTH_PX, DOCK_SINGLE_ROW_HEIGHT_PX),
                name = "EdenXrControlDock",
                pose = initialDockPose,
                parent = rootEntity
            ).apply {
                size = FloatSize2d(
                    initialDockWidth,
                    initialDockWidth * (DOCK_SINGLE_ROW_HEIGHT_PX.toFloat() / DOCK_WIDTH_PX.toFloat())
                )
                cornerRadius = 0.020f
            }
            dockPanelEntity = dockEntity
            attachDockEntityComponents(xrSession, dockEntity)
            updateDockPanelBounds()
        } catch (t: Throwable) {
            Log.error("[XrSpatial] Failed to create XR control dock PanelEntity: ${t.message}")
        }

        // Apply passthrough room dimmer & hand off primary Vulkan surface to SurfaceEntity
        applyPassthroughMode(XrPreferences.xrPassthroughMode)
        pushCurrentStereoConfigToNative()
        activity.onXrPrimarySurfaceChanged(screenEntity.getSurface())

        if (emulationStarted) {
            applyPerGameStereoProfile()
        }
        updateStereoControlsUi()
        updateMainPanelVisibility()
        startFpsMonitor()
        resetIdleDimTimer()
        activity.onXrSpatialStateChanged(true)
    }

    private fun deactivateSpatialEntities() {
        if (!isSpatialModeActive && screenSurfaceEntity == null && dockPanelEntity == null) {
            return
        }
        Log.info("[XrSpatial] Deactivating XR spatial entities")
        isSpatialModeActive = false
        stopFpsMonitor()
        cancelIdleDimTimer()
        toolsTrayVisible = false
        stripCollapsed = false

        val oldDock = dockPanelEntity
        val oldScreen = screenSurfaceEntity
        val oldRoot = xrRootEntity
        dockPanelEntity = null
        screenSurfaceEntity = null
        xrRootEntity = null
        primaryControlBar = null
        stereoTuningBar = null
        toolsTray = null
        collapsedPill = null
        stereoToggleButton = null
        sepLabel = null
        convLabel = null
        pauseButton = null
        layoutButton = null
        dimmerButton = null
        dockedButton = null
        swapEyesButton = null
        fpsLabel = null

        // Disable SBS stereo output when leaving Full Space back to 2D Home Space panel.
        NativeLibrary.setStereoConfig(
            false,
            XrPreferences.xrStereoSeparation,
            XrPreferences.xrStereoConvergence,
            XrPreferences.xrStereoHudPopout,
            XrPreferences.xrStereoSwapEyes
        )

        runCatching {
            session?.scene?.spatialEnvironment?.preferredPassthroughOpacity =
                SpatialEnvironment.NO_PASSTHROUGH_OPACITY_PREFERENCE
        }

        try {
            session?.scene?.mainPanelEntity?.apply {
                setAlpha(1.0f)
                setScale(1.0f)
                setEnabled(true)
            }
        } catch (_: Throwable) {
        }

        if (!activity.isFinishing && !activity.isDestroyed) {
            activity.onXrPrimarySurfaceCleared()
            activity.onXrSpatialStateChanged(false)
        }

        runCatching { oldDock?.parent = null }
        runCatching { oldScreen?.parent = null }
        runCatching { oldRoot?.parent = null }
        activity.window?.decorView?.postDelayed({
            oldDock.hashCode()
            oldScreen.hashCode()
            oldRoot.hashCode()
        }, 250L)
    }

    private fun attachScreenEntityComponents(
        xrSession: Session,
        entity: SurfaceEntity,
        initialSize: FloatSize2d
    ) {
        runCatching {
            val movable = MovableComponent.createSystemMovable(xrSession, false)
            movable.addMoveListener(object : EntityMoveListener {
                override fun onMoveEnd(
                    entity: Entity,
                    finalInputRay: Ray,
                    finalPose: Pose,
                    finalScale: Float,
                    updatedParent: Entity?
                ) {
                    persistScreenLayout(finalPose, currentScreenWidthM)
                }
            })
            entity.addComponent(movable)
        }.onFailure {
            Log.warning("[XrSpatial] MovableComponent not attached to screen: ${it.message}")
        }

        runCatching {
            val resizable = ResizableComponent.create(
                xrSession,
                FloatSize3d(MIN_SCREEN_WIDTH_M, MIN_SCREEN_WIDTH_M / SCREEN_ASPECT_RATIO, 0.0f),
                FloatSize3d(MAX_SCREEN_WIDTH_M, MAX_SCREEN_WIDTH_M / SCREEN_ASPECT_RATIO, 0.0f)
            ) { event ->
                if (event.resizeState == ResizeEvent.ResizeState.ONGOING ||
                    event.resizeState == ResizeEvent.ResizeState.END
                ) {
                    val newWidth = event.newSize.width.coerceIn(MIN_SCREEN_WIDTH_M, MAX_SCREEN_WIDTH_M)
                    val newHeight = newWidth / SCREEN_ASPECT_RATIO
                    currentScreenWidthM = newWidth
                    entity.shape = SurfaceEntity.Shape.Quad(FloatSize2d(newWidth, newHeight))
                    if (event.resizeState == ResizeEvent.ResizeState.END) {
                        updateScreenSurfaceResolution(entity)
                        persistScreenLayout(entity.getPose(), newWidth)
                    }
                }
            }
            resizable.isFixedAspectRatioEnabled = true
            resizable.affordanceSize = FloatSize3d(initialSize.width, initialSize.height, 0.0f)
            entity.addComponent(resizable)
        }.onFailure {
            Log.warning("[XrSpatial] ResizableComponent not attached to screen: ${it.message}")
        }
    }

    private fun attachDockEntityComponents(xrSession: Session, entity: PanelEntity) {
        runCatching {
            val movable = MovableComponent.createSystemMovable(xrSession, false)
            movable.addMoveListener(object : EntityMoveListener {
                override fun onMoveEnd(
                    entity: Entity,
                    finalInputRay: Ray,
                    finalPose: Pose,
                    finalScale: Float,
                    updatedParent: Entity?
                ) {
                    persistDockLayout(finalPose, currentDockWidthM)
                }
            })
            entity.addComponent(movable)
        }.onFailure {
            Log.warning("[XrSpatial] MovableComponent not attached to control dock: ${it.message}")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createControlDockView(context: Context): View {
        val rootFrame = XrGamepadForwardingContainer(context, activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val stack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Expandable Tools tray (sits above the primary bar when opened)
        val tray = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 10, 16, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC151A24"))
                cornerRadius = 28f
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 10
            }
        }
        toolsTray = tray

        val pauseBtn = createControlButton(
            context,
            if (NativeLibrary.isPaused()) context.getString(R.string.xr_resume) else context.getString(R.string.xr_pause)
        ) {
            wakeControlStrip()
            togglePause()
        }
        pauseButton = pauseBtn

        val layoutBtn = createControlButton(
            context,
            formatLayoutPresetLabel(XrPreferences.xrLayoutPreset)
        ) {
            wakeControlStrip()
            cycleLayoutPreset()
        }
        layoutButton = layoutBtn

        val dimBtn = createControlButton(
            context,
            formatPassthroughLabel(XrPreferences.xrPassthroughMode)
        ) {
            wakeControlStrip()
            cyclePassthroughMode()
        }
        dimmerButton = dimBtn

        val dockedBtn = createControlButton(
            context,
            formatDockedLabel(BooleanSetting.USE_DOCKED_MODE.getBoolean())
        ) {
            wakeControlStrip()
            toggleDockedMode()
        }
        dockedButton = dockedBtn

        val swapBtn = createControlButton(
            context,
            formatSwapEyesLabel(XrPreferences.xrStereoSwapEyes)
        ) {
            wakeControlStrip()
            toggleSwapEyes()
        }
        swapEyesButton = swapBtn

        val resetStereoBtn = createControlButton(context, context.getString(R.string.xr_stereo_reset)) {
            wakeControlStrip()
            resetCurrentGameStereoPreset()
        }

        val recenterBtn = createControlButton(context, context.getString(R.string.xr_recenter)) {
            wakeControlStrip()
            recenterPanels()
            setToolsTrayVisible(false)
        }

        tray.addView(pauseBtn)
        tray.addView(layoutBtn)
        tray.addView(dimBtn)
        tray.addView(dockedBtn)
        tray.addView(swapBtn)
        tray.addView(resetStereoBtn)
        tray.addView(recenterBtn)

        // Stereo 3D live tuning sub-bar (visible whenever Stereo 3D is ON)
        val tuningBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 8, 16, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8162030"))
                cornerRadius = 24f
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 10
            }
        }
        stereoTuningBar = tuningBar

        val sepMinusBtn = createControlButton(context, "-") {
            wakeControlStrip()
            adjustStereoSeparation(-0.005f)
        }
        val sepText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(10, 0, 10, 0)
        }
        sepLabel = sepText
        val sepPlusBtn = createControlButton(context, "+") {
            wakeControlStrip()
            adjustStereoSeparation(0.005f)
        }

        val convMinusBtn = createControlButton(context, "-") {
            wakeControlStrip()
            adjustStereoConvergence(false)
        }
        val convText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(10, 0, 10, 0)
        }
        convLabel = convText
        val convPlusBtn = createControlButton(context, "+") {
            wakeControlStrip()
            adjustStereoConvergence(true)
        }

        tuningBar.addView(sepMinusBtn)
        tuningBar.addView(sepText)
        tuningBar.addView(sepPlusBtn)
        tuningBar.addView(convMinusBtn)
        tuningBar.addView(convText)
        tuningBar.addView(convPlusBtn)

        // Primary sleek XR control bar
        val controlBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 12, 16, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F0181C26"))
                cornerRadius = 30f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnHoverListener { _, _ ->
                wakeControlStrip()
                false
            }
        }
        primaryControlBar = controlBar

        val menuBtn = createControlButton(context, context.getString(R.string.xr_menu)) {
            wakeControlStrip()
            toggleInGameMenuPanel()
        }

        val quickBtn = createControlButton(context, context.getString(R.string.xr_quick_settings)) {
            wakeControlStrip()
            openQuickSettingsPanel()
        }

        val stereoBtn = createControlButton(context, context.getString(R.string.xr_stereo_off)) {
            wakeControlStrip()
            toggleStereo3d()
        }
        stereoToggleButton = stereoBtn

        val toolsBtn = createControlButton(context, context.getString(R.string.xr_tools)) {
            wakeControlStrip()
            toggleToolsTray()
        }

        val exitBtn = createControlButton(context, context.getString(R.string.xr_2d_panel)) {
            activity.window?.decorView?.post { exitSpatialMode() }
        }

        val fpsText = TextView(context).apply {
            text = context.getString(R.string.xr_fps_idle)
            setTextColor(Color.parseColor("#FFB0BAC9"))
            textSize = 14f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(14, 8, 14, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF10131C"))
                cornerRadius = 20f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(6, 0, 6, 0)
            }
        }
        fpsLabel = fpsText

        val hideBtn = createControlButton(context, context.getString(R.string.xr_collapse)) {
            setStripCollapsed(true)
        }

        controlBar.addView(menuBtn)
        controlBar.addView(quickBtn)
        controlBar.addView(stereoBtn)
        controlBar.addView(toolsBtn)
        controlBar.addView(exitBtn)
        controlBar.addView(fpsText)
        controlBar.addView(hideBtn)

        stack.addView(tray)
        stack.addView(tuningBar)
        stack.addView(controlBar)
        rootFrame.addView(stack)

        // Minimal corner pill shown when collapsed
        val expandPill = createControlButton(context, context.getString(R.string.xr_expand)) {
            setStripCollapsed(false)
        }.apply {
            alpha = 0.78f
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = 8
            }
        }
        collapsedPill = expandPill
        rootFrame.addView(expandPill)

        updateStereoControlsUi()
        return rootFrame
    }

    private fun createControlButton(
        context: Context,
        label: String,
        onClick: () -> Unit
    ): Button = Button(context).apply {
        text = label
        isAllCaps = false
        isSingleLine = true
        isFocusable = false
        isFocusableInTouchMode = false
        setTextColor(Color.WHITE)
        textSize = 15f
        minimumWidth = 0
        minWidth = 0
        minimumHeight = 0
        minHeight = 0
        setPadding(18, 10, 18, 10)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#FF2A3142"))
            cornerRadius = 22f
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(5, 0, 5, 0)
        }
        setOnClickListener { onClick() }
    }

    private fun toggleToolsTray() {
        setToolsTrayVisible(!toolsTrayVisible)
    }

    private fun setToolsTrayVisible(visible: Boolean) {
        toolsTrayVisible = visible
        toolsTray?.visibility = if (visible && !stripCollapsed) View.VISIBLE else View.GONE
        if (visible) {
            pauseButton?.text = if (NativeLibrary.isPaused()) {
                activity.getString(R.string.xr_resume)
            } else {
                activity.getString(R.string.xr_pause)
            }
            dockedButton?.text = formatDockedLabel(BooleanSetting.USE_DOCKED_MODE.getBoolean())
        }
        updateDockPanelBounds()
    }

    private fun setStripCollapsed(collapsed: Boolean) {
        stripCollapsed = collapsed
        primaryControlBar?.visibility = if (collapsed) View.GONE else View.VISIBLE
        stereoTuningBar?.visibility =
            if (!collapsed && resolveStereoEnabledForCurrentGame()) View.VISIBLE else View.GONE
        toolsTray?.visibility = if (!collapsed && toolsTrayVisible) View.VISIBLE else View.GONE
        collapsedPill?.visibility = if (collapsed) View.VISIBLE else View.GONE
        updateDockPanelBounds()
        if (!collapsed) {
            wakeControlStrip()
        } else {
            cancelIdleDimTimer()
        }
    }

    private fun updateDockPanelBounds() {
        val dock = dockPanelEntity ?: return
        val stereoRowVisible = !stripCollapsed && resolveStereoEnabledForCurrentGame()
        val toolsRowVisible = !stripCollapsed && toolsTrayVisible
        val (wPx, hPx, widthM) = when {
            stripCollapsed -> Triple(DOCK_COLLAPSED_WIDTH_PX, DOCK_COLLAPSED_HEIGHT_PX, 0.24f)
            stereoRowVisible && toolsRowVisible -> Triple(DOCK_WIDTH_PX, DOCK_TRIPLE_ROW_HEIGHT_PX, currentDockWidthM)
            stereoRowVisible || toolsRowVisible -> Triple(DOCK_WIDTH_PX, DOCK_DOUBLE_ROW_HEIGHT_PX, currentDockWidthM)
            else -> Triple(DOCK_WIDTH_PX, DOCK_SINGLE_ROW_HEIGHT_PX, currentDockWidthM)
        }
        val heightM = widthM * (hPx.toFloat() / wPx.toFloat())
        runCatching {
            dock.sizeInPixels = IntSize2d(wPx, hPx)
            dock.size = FloatSize2d(widthM, heightM)
        }.onFailure {
            Log.warning("[XrSpatial] Failed updating dock panel bounds: ${it.message}")
        }
    }

    private fun wakeControlStrip() {
        primaryControlBar?.animate()?.alpha(1.0f)?.setDuration(150L)?.start()
        stereoTuningBar?.animate()?.alpha(1.0f)?.setDuration(150L)?.start()
        resetIdleDimTimer()
    }

    private fun resetIdleDimTimer() {
        cancelIdleDimTimer()
        if (!isSpatialModeActive || stripCollapsed) return
        val r = Runnable {
            if (isSpatialModeActive && !stripCollapsed && !toolsTrayVisible) {
                primaryControlBar?.animate()?.alpha(IDLE_STRIP_ALPHA)?.setDuration(400L)?.start()
                stereoTuningBar?.animate()?.alpha(IDLE_STRIP_ALPHA)?.setDuration(400L)?.start()
            }
        }
        idleDimRunnable = r
        uiHandler.postDelayed(r, IDLE_DIM_DELAY_MS)
    }

    private fun cancelIdleDimTimer() {
        idleDimRunnable?.let { uiHandler.removeCallbacks(it) }
        idleDimRunnable = null
    }

    private fun togglePause() {
        if (!NativeLibrary.isRunning()) return
        if (NativeLibrary.isPaused()) {
            NativeLibrary.unpauseEmulation()
            pauseButton?.text = activity.getString(R.string.xr_pause)
        } else {
            NativeLibrary.pauseEmulation()
            pauseButton?.text = activity.getString(R.string.xr_resume)
        }
    }

    private fun formatDockedLabel(docked: Boolean): String =
        activity.getString(if (docked) R.string.xr_docked else R.string.xr_handheld)

    private fun toggleDockedMode() {
        val next = !BooleanSetting.USE_DOCKED_MODE.getBoolean()
        BooleanSetting.USE_DOCKED_MODE.setBoolean(next)
        NativeConfig.saveGlobalConfig()
        NativeLibrary.applySettings()
        dockedButton?.text = formatDockedLabel(next)
    }

    private fun formatSwapEyesLabel(swapped: Boolean): String =
        activity.getString(if (swapped) R.string.xr_eyes_swapped else R.string.xr_eyes_normal)

    private fun toggleSwapEyes() {
        val next = !XrPreferences.xrStereoSwapEyes
        XrPreferences.xrStereoSwapEyes = next
        swapEyesButton?.text = formatSwapEyesLabel(next)
        pushCurrentStereoConfigToNative()
    }

    private fun formatLayoutPresetLabel(preset: Int): String = when (preset) {
        XrPreferences.LAYOUT_CINEMA -> activity.getString(R.string.xr_layout_cinema)
        XrPreferences.LAYOUT_COMPACT -> activity.getString(R.string.xr_layout_compact)
        else -> activity.getString(R.string.xr_layout_theater)
    }

    private fun cycleLayoutPreset() {
        val next = (XrPreferences.xrLayoutPreset + 1) % 3
        XrPreferences.xrLayoutPreset = next
        XrPreferences.clearXrCustomLayouts()
        layoutButton?.text = formatLayoutPresetLabel(next)
        applyLayoutPreset(next)
    }

    private fun applyLayoutPreset(preset: Int) {
        val (screenPose, screenSize, dockPose, dockSize) = when (preset) {
            XrPreferences.LAYOUT_CINEMA -> QuadLayout(
                CINEMA_SCREEN_POSE,
                CINEMA_SCREEN_SIZE_M,
                CINEMA_DOCK_POSE,
                CINEMA_DOCK_SIZE_M
            )

            XrPreferences.LAYOUT_COMPACT -> QuadLayout(
                COMPACT_SCREEN_POSE,
                COMPACT_SCREEN_SIZE_M,
                COMPACT_DOCK_POSE,
                COMPACT_DOCK_SIZE_M
            )

            else -> QuadLayout(
                THEATER_SCREEN_POSE,
                THEATER_SCREEN_SIZE_M,
                THEATER_DOCK_POSE,
                THEATER_DOCK_SIZE_M
            )
        }
        currentScreenWidthM = screenSize.width
        currentDockWidthM = dockSize.width

        screenSurfaceEntity?.apply {
            setPose(screenPose)
            shape = SurfaceEntity.Shape.Quad(screenSize)
            updateScreenSurfaceResolution(this)
        }
        dockPanelEntity?.apply {
            setPose(dockPose)
            updateDockPanelBounds()
        }
    }

    private data class QuadLayout(
        val screenPose: Pose,
        val screenSize: FloatSize2d,
        val dockPose: Pose,
        val dockSize: FloatSize2d
    )

    private fun formatPassthroughLabel(mode: Int): String = when (mode) {
        XrPreferences.PASSTHROUGH_DIM -> activity.getString(R.string.xr_dim_medium)
        XrPreferences.PASSTHROUGH_DARK -> activity.getString(R.string.xr_dim_dark)
        else -> activity.getString(R.string.xr_dim_full)
    }

    private fun cyclePassthroughMode() {
        val next = (XrPreferences.xrPassthroughMode + 1) % 3
        XrPreferences.xrPassthroughMode = next
        dimmerButton?.text = formatPassthroughLabel(next)
        applyPassthroughMode(next)
    }

    private fun applyPassthroughMode(mode: Int) {
        val opacity = when (mode) {
            XrPreferences.PASSTHROUGH_DIM -> 0.35f
            XrPreferences.PASSTHROUGH_DARK -> 0.0f
            else -> SpatialEnvironment.NO_PASSTHROUGH_OPACITY_PREFERENCE
        }
        runCatching {
            session?.scene?.spatialEnvironment?.preferredPassthroughOpacity = opacity
        }.onFailure {
            Log.warning("[XrSpatial] Failed to set passthrough opacity=$opacity: ${it.message}")
        }
    }

    private fun resolveInitialScreenLayout(): Pair<Pose, Float> {
        if (XrPreferences.xrHasCustomScreenLayout) {
            XrPreferences.loadXrPose(XrPreferences.PREF_SCREEN_POSE)?.let { arr ->
                val pose = Pose(
                    Vector3(arr[0], arr[1], arr[2]),
                    Quaternion(arr[3], arr[4], arr[5], arr[6])
                )
                val width = arr[7].coerceIn(MIN_SCREEN_WIDTH_M, MAX_SCREEN_WIDTH_M)
                return pose to width
            }
        }
        return when (XrPreferences.xrLayoutPreset) {
            XrPreferences.LAYOUT_CINEMA -> CINEMA_SCREEN_POSE to CINEMA_SCREEN_SIZE_M.width
            XrPreferences.LAYOUT_COMPACT -> COMPACT_SCREEN_POSE to COMPACT_SCREEN_SIZE_M.width
            else -> THEATER_SCREEN_POSE to THEATER_SCREEN_SIZE_M.width
        }
    }

    private fun resolveInitialDockLayout(): Pair<Pose, Float> {
        if (XrPreferences.xrHasCustomDockLayout) {
            XrPreferences.loadXrPose(XrPreferences.PREF_DOCK_POSE)?.let { arr ->
                val pose = Pose(
                    Vector3(arr[0], arr[1], arr[2]),
                    Quaternion(arr[3], arr[4], arr[5], arr[6])
                )
                val width = arr[7].coerceIn(0.45f, 1.40f)
                return pose to width
            }
        }
        return when (XrPreferences.xrLayoutPreset) {
            XrPreferences.LAYOUT_CINEMA -> CINEMA_DOCK_POSE to CINEMA_DOCK_SIZE_M.width
            XrPreferences.LAYOUT_COMPACT -> COMPACT_DOCK_POSE to COMPACT_DOCK_SIZE_M.width
            else -> THEATER_DOCK_POSE to THEATER_DOCK_SIZE_M.width
        }
    }

    private fun persistScreenLayout(pose: Pose, width: Float) {
        XrPreferences.saveXrPose(
            XrPreferences.PREF_SCREEN_POSE,
            pose.translation.x,
            pose.translation.y,
            pose.translation.z,
            pose.rotation.x,
            pose.rotation.y,
            pose.rotation.z,
            pose.rotation.w,
            width
        )
        XrPreferences.xrHasCustomScreenLayout = true
    }

    private fun persistDockLayout(pose: Pose, width: Float) {
        XrPreferences.saveXrPose(
            XrPreferences.PREF_DOCK_POSE,
            pose.translation.x,
            pose.translation.y,
            pose.translation.z,
            pose.rotation.x,
            pose.rotation.y,
            pose.rotation.z,
            pose.rotation.w,
            width
        )
        XrPreferences.xrHasCustomDockLayout = true
    }

    private fun resolveStereoEnabledForCurrentGame(): Boolean {
        val tid = currentTitleIdHex
        if (tid != null) {
            XrPreferences.getGameStereoEnabled(tid)?.let { return it }
        }
        return XrPreferences.xrStereoEnabled
    }

    private fun resolveStereoParamsForCurrentGame(): StereoPreset {
        val tid = currentTitleIdHex
        val builtIn = tid?.let { XrPreferences.getBuiltInStereoPreset(activity, it) }
        activeStereoPresetBadge = builtIn != null
        val sep = tid?.let { XrPreferences.getGameStereoSeparation(it) }
            ?: builtIn?.separation
            ?: XrPreferences.xrStereoSeparation
        val conv = tid?.let { XrPreferences.getGameStereoConvergence(it) }
            ?: builtIn?.convergence
            ?: XrPreferences.xrStereoConvergence
        val hud = builtIn?.hudPopout ?: XrPreferences.xrStereoHudPopout
        return StereoPreset(
            separation = sep,
            convergence = conv,
            hudPopout = hud,
            autoConvergence = builtIn?.autoConvergence ?: false,
            depthInverted = builtIn?.depthInverted ?: false,
            isBuiltInProfile = builtIn != null
        )
    }

    private fun applyPerGameStereoProfile() {
        if (perGameProfileApplied) return
        perGameProfileApplied = true
        val preset = resolveStereoParamsForCurrentGame()
        XrPreferences.xrStereoSeparation = preset.separation
        XrPreferences.xrStereoConvergence = preset.convergence
        XrPreferences.xrStereoHudPopout = preset.hudPopout
        if (isSpatialModeActive) {
            applyStereoModeToSurfaceAndNative(resolveStereoEnabledForCurrentGame())
        }
        if (preset.isBuiltInProfile) {
            Log.info(
                "[XrSpatial] Applied Eden-Stereo preset for $currentTitleIdHex: " +
                    "sep=${preset.separation}, conv=${preset.convergence}"
            )
        }
    }

    private fun resetCurrentGameStereoPreset() {
        val tid = currentTitleIdHex
        if (tid != null) {
            XrPreferences.clearGameStereoOverride(tid)
        }
        perGameProfileApplied = false
        applyPerGameStereoProfile()
        Toast.makeText(
            activity,
            activity.getString(R.string.xr_stereo_reset_toast),
            Toast.LENGTH_SHORT
        ).show()
    }

    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    private fun applyStereoModeToSurfaceAndNative(enabled: Boolean) {
        val screenEntity = screenSurfaceEntity
        if (screenEntity != null) {
            screenEntity.stereoMode = if (enabled) {
                SurfaceEntity.StereoMode.SIDE_BY_SIDE
            } else {
                SurfaceEntity.StereoMode.MONO
            }
            updateScreenSurfaceResolution(screenEntity)
        }
        pushCurrentStereoConfigToNative(enabledOverride = enabled)
        updateStereoControlsUi()
    }

    private fun pushCurrentStereoConfigToNative(enabledOverride: Boolean? = null) {
        val enabled = (enabledOverride ?: resolveStereoEnabledForCurrentGame()) && isSpatialModeActive
        NativeLibrary.setStereoConfig(
            enabled,
            XrPreferences.xrStereoSeparation,
            XrPreferences.xrStereoConvergence,
            XrPreferences.xrStereoHudPopout,
            XrPreferences.xrStereoSwapEyes
        )
    }

    private fun toggleStereo3d() {
        val nextEnabled = !resolveStereoEnabledForCurrentGame()
        XrPreferences.xrStereoEnabled = nextEnabled
        currentTitleIdHex?.let { XrPreferences.setGameStereoEnabled(it, nextEnabled) }
        applyStereoModeToSurfaceAndNative(nextEnabled)
    }

    private fun adjustStereoSeparation(delta: Float) {
        val updated = (XrPreferences.xrStereoSeparation + delta).coerceIn(0.002f, 0.15f)
        XrPreferences.xrStereoSeparation = updated
        currentTitleIdHex?.let { XrPreferences.setGameStereoSeparation(it, updated) }
        pushCurrentStereoConfigToNative()
        updateStereoControlsUi()
    }

    private fun adjustStereoConvergence(increase: Boolean) {
        val current = XrPreferences.xrStereoConvergence.coerceAtLeast(0.05f)
        // Multiplicative step works smoothly whether a game's convergence is 1.0 or 500.0
        val factor = if (increase) 1.15f else (1.0f / 1.15f)
        val updated = (current * factor).coerceIn(0.05f, 5000.0f)
        XrPreferences.xrStereoConvergence = updated
        currentTitleIdHex?.let { XrPreferences.setGameStereoConvergence(it, updated) }
        pushCurrentStereoConfigToNative()
        updateStereoControlsUi()
    }

    private fun updateStereoControlsUi() {
        val enabled = resolveStereoEnabledForCurrentGame()
        stereoToggleButton?.apply {
            text = if (enabled) {
                if (activeStereoPresetBadge) {
                    activity.getString(R.string.xr_stereo_on_preset)
                } else {
                    activity.getString(R.string.xr_stereo_on)
                }
            } else {
                activity.getString(R.string.xr_stereo_off)
            }
            (background as? GradientDrawable)?.setColor(
                Color.parseColor(if (enabled) "#FF1E6B52" else "#FF2A3142")
            )
        }
        stereoTuningBar?.visibility = if (enabled && !stripCollapsed) View.VISIBLE else View.GONE
        updateDockPanelBounds()
        val sepPct = (XrPreferences.xrStereoSeparation * 1000f).toInt()
        sepLabel?.text = activity.getString(R.string.xr_sep_format, sepPct / 10.0f)
        val conv = XrPreferences.xrStereoConvergence
        convLabel?.text = if (conv >= 100f) {
            activity.getString(R.string.xr_conv_int_format, conv.toInt())
        } else {
            activity.getString(R.string.xr_conv_float_format, conv)
        }
    }

    private fun computeScreenPixelDimensions(stereoEnabled: Boolean, widthMeters: Float): IntSize2d {
        // In MONO 2D mode: crisp 1920x1080 (or 2560x1440 when enlarged into Cinema scale).
        // In SIDE_BY_SIDE 3D mode: 2560x720 (1280x720 per eye) stays well within Impress/Adreno
        // surface limits while matching Switch native 720p per eye cleanly.
        val isLarge = widthMeters >= LARGE_SCREEN_WIDTH_THRESHOLD_M
        return if (stereoEnabled) {
            IntSize2d(2560, 720)
        } else {
            if (isLarge) IntSize2d(2560, 1440) else IntSize2d(1920, 1080)
        }
    }

    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    private fun updateScreenSurfaceResolution(entity: SurfaceEntity) {
        val stereoEnabled = resolveStereoEnabledForCurrentGame()
        val newPixels = computeScreenPixelDimensions(stereoEnabled, currentScreenWidthM)
        runCatching {
            entity.setSurfacePixelDimensions(newPixels)
            NativeLibrary.surfaceChanged(entity.getSurface())
            Log.info(
                "[XrSpatial] Updated screen SurfaceEntity pixels to ${newPixels.width}x${newPixels.height} " +
                    "(stereo=$stereoEnabled, width=${currentScreenWidthM}m)"
            )
        }.onFailure {
            Log.warning("[XrSpatial] Failed updating screen SurfaceEntity resolution: ${it.message}")
        }
    }

    private fun startFpsMonitor() {
        stopFpsMonitor()
        val runnable = object : Runnable {
            override fun run() {
                if (!isSpatialModeActive || activity.isFinishing || activity.isDestroyed) {
                    return
                }
                val label = fpsLabel
                if (label != null && NativeLibrary.isRunning()) {
                    val stats = NativeLibrary.getPerfStats()
                    // stats[1] = average_game_fps, stats[3] = emulation_speed
                    val fps = if (stats.size > 1) (stats[1] + 0.5).toInt() else 0
                    val speed = if (stats.size > 3) (stats[3] * 100.0 + 0.5).toInt() else 0
                    if (fps > 0) {
                        val text = activity.getString(R.string.xr_fps_format, fps, speed)
                        label.text = text
                        collapsedPill?.text = "${activity.getString(R.string.xr_expand)} • ${fps}fps"
                        val color = when {
                            speed >= 95 -> "#FF8BE9A0"
                            speed >= 75 -> "#FFFFD166"
                            else -> "#FFFF7B7B"
                        }
                        label.setTextColor(Color.parseColor(color))
                    } else {
                        label.text = activity.getString(R.string.xr_fps_idle)
                        label.setTextColor(Color.parseColor("#FFB0BAC9"))
                    }
                }
                uiHandler.postDelayed(this, FPS_UPDATE_INTERVAL_MS)
            }
        }
        fpsUpdater = runnable
        uiHandler.post(runnable)
    }

    private fun stopFpsMonitor() {
        fpsUpdater?.let { uiHandler.removeCallbacks(it) }
        fpsUpdater = null
    }

    private fun toggleInGameMenuPanel() {
        val nextVisible = !menuVisible
        menuVisible = nextVisible
        updateMainPanelVisibility()
        if (nextVisible) {
            activity.openInGameDrawer()
        } else {
            activity.closeInGameDrawers()
        }
    }

    private fun openQuickSettingsPanel() {
        menuVisible = true
        updateMainPanelVisibility()
        activity.openQuickSettingsDrawer()
    }

    private fun recenterPanels() {
        XrPreferences.clearXrCustomLayouts()
        xrRootEntity?.apply {
            setPose(Pose.Identity)
            setScale(1.0f)
        }
        applyLayoutPreset(XrPreferences.xrLayoutPreset)
        if (menuVisible) {
            runCatching {
                session?.scene?.mainPanelEntity?.apply {
                    setPose(MENU_PANEL_POSE)
                    setScale(MENU_PANEL_SCALE)
                }
            }
        }
    }

    private fun updateMainPanelVisibility() {
        val mainPanel = session?.scene?.mainPanelEntity ?: return
        val hasDialog = activeDialogs.isNotEmpty()
        val shouldShowMainPanel = !emulationStarted || menuVisible || hasDialog
        runCatching {
            // Keep MainPanelEntity enabled even when hidden during gameplay so Android XR's
            // InputDispatcher preserves EmulationActivity focus for Bluetooth gamepads!
            mainPanel.setEnabled(true)
            if (shouldShowMainPanel) {
                mainPanel.setAlpha(1.0f)
                when {
                    hasDialog -> {
                        mainPanel.setPose(DIALOG_PANEL_POSE)
                        mainPanel.setScale(DIALOG_PANEL_SCALE)
                    }

                    menuVisible -> {
                        mainPanel.setPose(MENU_PANEL_POSE)
                        mainPanel.setScale(MENU_PANEL_SCALE)
                    }

                    else -> {
                        mainPanel.setPose(LOADING_PANEL_POSE)
                        mainPanel.setScale(1.0f)
                    }
                }
            } else {
                mainPanel.setAlpha(0.0f)
                mainPanel.setScale(0.001f)
                mainPanel.setPose(HIDDEN_MAIN_PANEL_POSE)
            }
        }
    }

    private fun applyInitialXrDefaults() {
        if (XrPreferences.xrInitialDefaultsApplied) return
        XrPreferences.xrInitialDefaultsApplied = true
        // On Android XR headsets/glasses: hide phone touch overlay and enable async shader
        // building + immediate present to avoid 72/90Hz XR FIFO VSync stalls.
        BooleanSetting.SHOW_INPUT_OVERLAY.setBoolean(false)
        BooleanSetting.RENDERER_ASYNCHRONOUS_SHADERS.setBoolean(true)
        org.yuzu.yuzu_emu.features.settings.model.IntSetting.RENDERER_VSYNC.setInt(0)
        NativeConfig.saveGlobalConfig()
        Log.info("[XrSpatial] Applied initial Android XR defaults (touch overlay hidden, async shaders on, VSync immediate)")
    }

    /**
     * Forwards gamepad key and joystick events from the floating XR control dock
     * straight to [EmulationActivity] so controllers keep working regardless of panel focus.
     */
    private class XrGamepadForwardingContainer(
        context: Context,
        private val activity: EmulationActivity
    ) : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (activity.dispatchKeyEvent(event)) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            if (activity.dispatchGenericMotionEvent(event)) {
                return true
            }
            return super.dispatchGenericMotionEvent(event)
        }
    }

    companion object {
        private const val SCREEN_ASPECT_RATIO = 16f / 9f
        private const val MIN_SCREEN_WIDTH_M = 0.55f
        private const val MAX_SCREEN_WIDTH_M = 3.20f
        private const val LARGE_SCREEN_WIDTH_THRESHOLD_M = 1.65f

        private const val DOCK_WIDTH_PX = 1080
        private const val DOCK_SINGLE_ROW_HEIGHT_PX = 86
        private const val DOCK_DOUBLE_ROW_HEIGHT_PX = 162
        private const val DOCK_TRIPLE_ROW_HEIGHT_PX = 238
        private const val DOCK_COLLAPSED_WIDTH_PX = 280
        private const val DOCK_COLLAPSED_HEIGHT_PX = 72
        private const val DOCK_ASPECT_RATIO =
            DOCK_WIDTH_PX.toFloat() / DOCK_SINGLE_ROW_HEIGHT_PX.toFloat()

        private const val FPS_UPDATE_INTERVAL_MS = 1000L
        private const val IDLE_DIM_DELAY_MS = 6000L
        private const val IDLE_STRIP_ALPHA = 0.65f
        private const val EDGE_FEATHER_LR = 0.008f
        private const val EDGE_FEATHER_TB = 0.008f

        // Theater preset (default): large comfortable 16:9 screen + slim control bar tucked right underneath.
        private val THEATER_SCREEN_SIZE_M = FloatSize2d(1.35f, 1.35f / SCREEN_ASPECT_RATIO)
        private val THEATER_SCREEN_POSE = Pose(Vector3(0.0f, 0.08f, -0.08f))
        private val THEATER_DOCK_SIZE_M = FloatSize2d(0.84f, 0.84f / DOCK_ASPECT_RATIO)
        private val THEATER_DOCK_POSE = Pose(
            Vector3(0.0f, -0.37f, -0.02f),
            Quaternion.fromEulerAngles(-10.0f, 0.0f, 0.0f)
        )

        // Cinema preset: giant IMAX-style 16:9 screen + slim bar tucked cleanly underneath.
        private val CINEMA_SCREEN_SIZE_M = FloatSize2d(2.10f, 2.10f / SCREEN_ASPECT_RATIO)
        private val CINEMA_SCREEN_POSE = Pose(Vector3(0.0f, 0.14f, -0.35f))
        private val CINEMA_DOCK_SIZE_M = FloatSize2d(0.84f, 0.84f / DOCK_ASPECT_RATIO)
        private val CINEMA_DOCK_POSE = Pose(
            Vector3(0.0f, -0.52f, -0.26f),
            Quaternion.fromEulerAngles(-12.0f, 0.0f, 0.0f)
        )

        // Compact preset: desk-sized floating screen + tight slim bar directly beneath it.
        private val COMPACT_SCREEN_SIZE_M = FloatSize2d(0.88f, 0.88f / SCREEN_ASPECT_RATIO)
        private val COMPACT_SCREEN_POSE = Pose(Vector3(0.0f, 0.04f, 0.08f))
        private val COMPACT_DOCK_SIZE_M = FloatSize2d(0.74f, 0.74f / DOCK_ASPECT_RATIO)
        private val COMPACT_DOCK_POSE = Pose(
            Vector3(0.0f, -0.27f, 0.10f),
            Quaternion.fromEulerAngles(-8.0f, 0.0f, 0.0f)
        )

        private const val MENU_PANEL_SCALE = 1.20f
        private const val DIALOG_PANEL_SCALE = 1.15f
        private val LOADING_PANEL_POSE = Pose(Vector3(0.0f, 0.04f, 0.22f))
        private val HIDDEN_MAIN_PANEL_POSE = Pose(Vector3(0.0f, -5.0f, 3.0f))
        private val MENU_PANEL_POSE = Pose(
            Vector3(-0.08f, 0.02f, 0.36f),
            Quaternion.fromEulerAngles(0.0f, 5.0f, 0.0f)
        )
        private val DIALOG_PANEL_POSE = Pose(Vector3(0.0f, 0.0f, 0.32f))
    }
}
