/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.wm.shell.desktopmode.desktopfirst

import android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD
import android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM
import android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
import android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED
import android.app.WindowConfiguration.windowingModeToString
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.hardware.devicestate.DeviceState
import android.hardware.devicestate.DeviceStateManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.SystemProperties
import android.os.UserHandle
import android.provider.Settings
import android.provider.Settings.Global.DEVELOPMENT_FORCE_DESKTOP_MODE_ON_EXTERNAL_DISPLAYS
import android.util.IndentingPrintWriter
import android.view.Display.DEFAULT_DISPLAY
import android.view.IWindowManager
import android.view.InputDevice
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager.TRANSIT_CHANGE
import android.window.DesktopExperienceFlags
import android.window.WindowContainerTransaction
import com.android.internal.annotations.VisibleForTesting
import com.android.internal.protolog.ProtoLog
import com.android.window.flags.Flags
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import com.android.wm.shell.ShellTaskOrganizer
import com.android.wm.shell.common.DisplayController
import com.android.wm.shell.common.ShellExecutor
import com.android.wm.shell.desktopmode.DesktopTasksController
import com.android.wm.shell.desktopmode.desktopwallpaperactivity.DesktopWallpaperActivityTokenProvider
import com.android.wm.shell.protolog.ShellProtoLogGroup.WM_SHELL_DESKTOP_MODE
import com.android.wm.shell.shared.annotations.ShellMainThread
import com.android.wm.shell.shared.desktopmode.DesktopModeTransitionSource
import com.android.wm.shell.shared.desktopmode.DesktopState
import com.android.wm.shell.sysui.ShellCommandHandler
import com.android.wm.shell.sysui.ShellController
import com.android.wm.shell.sysui.ShellInit
import com.android.wm.shell.sysui.UserChangeListener
import com.android.wm.shell.transition.Transitions
import dagger.Lazy
import java.io.PrintWriter
import java.util.Optional

/** Controls the display windowing mode in desktop mode */
class DesktopDisplayModeController(
    private val context: Context,
    shellInit: ShellInit,
    private val shellCommandHandler: ShellCommandHandler,
    private val shellController: ShellController,
    private val transitions: Transitions,
    private val rootTaskDisplayAreaOrganizer: RootTaskDisplayAreaOrganizer,
    private val windowManager: IWindowManager,
    private val shellTaskOrganizer: ShellTaskOrganizer,
    private val desktopWallpaperActivityTokenProvider: DesktopWallpaperActivityTokenProvider,
    private val inputManager: InputManager,
    private val displayController: DisplayController,
    @ShellMainThread private val mainHandler: Handler,
    @ShellMainThread private val mainExecutor: ShellExecutor,
    private val desktopState: DesktopState,
    private val deviceStateManager: DeviceStateManager,
    private val desktopTasksController: Lazy<Optional<DesktopTasksController>>,
) {

    /**
     * Debug flag to indicate whether to force default display to be in desktop-first mode
     * regardless of required factors.
     */
    private val FORCE_DESKTOP_FIRST_ON_DEFAULT_DISPLAY =
        SystemProperties.getBoolean(
            "persist.wm.debug.force_desktop_first_on_default_display_for_testing",
            false,
        )

    private val inputDeviceListener =
        object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) {
                updateDefaultDisplayWindowingMode()
            }

            override fun onInputDeviceChanged(deviceId: Int) {
                updateDefaultDisplayWindowingMode()
            }

            override fun onInputDeviceRemoved(deviceId: Int) {
                updateDefaultDisplayWindowingMode()
            }
        }

    // True if the last notified device state is eligible for desktop-first.
    private var isDesktopFirstDeviceState = false

    // J716F "PC mode": user toggle (QS tile) that forces desktop-first on the built-in display.
    // OR-ed with the automatic keyboard+touchpad rule below; it never turns desktop-first off.
    private val pcModeObserver =
        object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val enabled = isPcModeEnabled()
                val justTurnedOff = applyPcModeRotation(enabled)
                updateDefaultDisplayWindowingMode()
                if (enabled) activatePcModeDesk()
                else if (justTurnedOff) moveDesktopWindowsToFullscreen()
            }
        }

    private val deviceStateCallback =
        object : DeviceStateManager.DeviceStateCallback {
            override fun onDeviceStateChanged(state: DeviceState) {
                val newIsDesktopFirstDeviceState =
                    // When the lid is fully closed (i.e., LID_CLOSED or DOCKED), usually touchpad
                    // or keyboard are disabled but we want to keep desktop-first mode.
                    state.hasProperty(
                        DeviceState.PROPERTY_LAPTOP_HARDWARE_CONFIGURATION_LID_CLOSED
                    ) ||
                        state.hasProperty(
                            DeviceState.PROPERTY_LAPTOP_HARDWARE_CONFIGURATION_DOCKED
                        ) ||
                        // When the lid is opened, the keyboard and touchpad get activated so in
                        // theory we don't need to override the desktop-first state by this OPEN
                        // state. But because the activation of input devices may have a slight
                        // delay which causes glitches, we here include this OPEN state in the list.
                        state.hasProperty(
                            DeviceState.PROPERTY_LAPTOP_HARDWARE_CONFIGURATION_LID_OPEN
                        )
                if (newIsDesktopFirstDeviceState == isDesktopFirstDeviceState) {
                    return
                }
                isDesktopFirstDeviceState = newIsDesktopFirstDeviceState
                updateDefaultDisplayWindowingMode()
            }
        }

    init {
        shellInit.addInitCallback({ onInit() }, this)
        inputManager.registerInputDeviceListener(inputDeviceListener, mainHandler)
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(PC_MODE_SETTING),
            /* notifyForDescendants= */ false,
            pcModeObserver,
        )
        if (Flags.enableDesktopFirstLaptopStateBugfix()) {
            deviceStateManager.registerCallback(mainExecutor, deviceStateCallback)
        }
    }

    private fun onInit() {
        shellCommandHandler.addDumpCallback(this::dump, this)
        // Reconcile after a reboot or a SystemUI restart: the rotation lock must match the toggle.
        applyPcModeRotation(isPcModeEnabled())
        // Defer until the other Shell init callbacks have initialized the desk controllers.
        mainHandler.post {
            if (isPcModeEnabled()) {
                updateDefaultDisplayWindowingMode()
                activatePcModeDesk()
            }
        }
        if (Flags.enableDesktopFirstUserChangeBugfix()) {
            shellController.addUserChangeListener(
                object : UserChangeListener {
                    override fun onUserChanged(newUserId: Int, userContext: Context) {
                        val displayIds = rootTaskDisplayAreaOrganizer.displayIds.toSet()
                        logV("onUserChanged newUserId=%d displays=%s", newUserId, displayIds)
                        // Changing a user results in reconfiguring a display so we here ensure the
                        // windowing mode.
                        displayIds.forEach { displayId ->
                            if (displayId == DEFAULT_DISPLAY) {
                                updateDefaultDisplayWindowingMode()
                            } else {
                                updateExternalDisplayWindowingMode(displayId)
                            }
                        }
                    }
                }
            )
        }
    }

    fun updateExternalDisplayWindowingMode(displayId: Int) {
        if (!DesktopExperienceFlags.ENABLE_DISPLAY_CONTENT_MODE_MANAGEMENT.isTrue) return

        val desktopModeSupported = desktopState.isDesktopModeSupportedOnDisplay(displayId)
        if (!desktopModeSupported) return

        // An external display should always be a freeform display when desktop mode is enabled.
        updateDisplayWindowingMode(displayId, DESKTOP_FIRST_DISPLAY_WINDOWING_MODE)
    }

    fun updateDefaultDisplayWindowingMode() {
        if (!DesktopExperienceFlags.ENABLE_DISPLAY_WINDOWING_MODE_SWITCHING.isTrue) return

        updateDisplayWindowingMode(DEFAULT_DISPLAY, getTargetWindowingModeForDefaultDisplay())
    }

    private fun updateDisplayWindowingMode(displayId: Int, targetDisplayWindowingMode: Int) {
        val tdaInfo = rootTaskDisplayAreaOrganizer.getDisplayAreaInfo(displayId)
        // A non-organized display (e.g., non-trusted virtual displays used in CTS) doesn't have
        // TDA.
        if (tdaInfo == null) {
            logW(
                "updateDisplayWindowingMode cannot find DisplayAreaInfo for displayId=%d. This " +
                    " could happen when the display is a non-trusted virtual display.",
                displayId,
            )
            return
        }
        val taskMoveAllowed = targetDisplayWindowingMode == DESKTOP_FIRST_DISPLAY_WINDOWING_MODE
        val currentDisplayWindowingMode = tdaInfo.configuration.windowConfiguration.windowingMode
        if (currentDisplayWindowingMode == targetDisplayWindowingMode) {
            // If the windowing mode is already as needed, just make sure that the task move allowed
            // bit is set correctly.
            // LINT.IfChange(setIsTaskMoveAllowed)
            val wct = WindowContainerTransaction()
            wct.setIsTaskMoveAllowed(tdaInfo.token, taskMoveAllowed)
            transitions.startTransition(TRANSIT_CHANGE, wct, /* handler= */ null)
            // LINT.ThenChange(/libs/WindowManager/Shell/src/com/android/wm/shell/desktopmode/multidesks/RootTaskDesksOrganizer.kt:updateTaskMoveAllowed)

            // Already in the target mode.
            return
        }

        logV(
            "Changing display#%d's windowing mode from %s to %s",
            displayId,
            windowingModeToString(currentDisplayWindowingMode),
            windowingModeToString(targetDisplayWindowingMode),
        )

        val wct = WindowContainerTransaction()
        wct.setWindowingMode(tdaInfo.token, targetDisplayWindowingMode)
        wct.setIsTaskMoveAllowed(tdaInfo.token, taskMoveAllowed)
        // A desk root reports the activity type of its children, so the loop below would pin a
        // desk that inherited FULLSCREEN (e.g. while PC mode was off) to FULLSCREEN and every
        // window opened in it afterwards would be fullscreen. Desk roots must stay FREEFORM.
        val deskRootIds =
            desktopTasksController.get().orElse(null)?.getDeskIds(displayId) ?: emptySet()
        shellTaskOrganizer
            .getRunningTasks(displayId)
            .filter { it.activityType == ACTIVITY_TYPE_STANDARD || it.taskId in deskRootIds }
            .forEach {
                if (it.taskId in deskRootIds) {
                    wct.setWindowingMode(it.token, WINDOWING_MODE_FREEFORM)
                    return@forEach
                }
                // Tasks inside a desk inherit its windowing mode; don't pin them either.
                if (it.parentTaskId in deskRootIds) return@forEach
                // With multi-desks, display windowing mode doesn't affect the windowing
                // mode of freeform tasks but fullscreen tasks which are the direct children
                // of TDA.
                if (it.windowingMode == WINDOWING_MODE_FULLSCREEN) {
                    if (targetDisplayWindowingMode == DESKTOP_FIRST_DISPLAY_WINDOWING_MODE) {
                        wct.setWindowingMode(it.token, WINDOWING_MODE_FULLSCREEN)
                    } else {
                        wct.setWindowingMode(it.token, WINDOWING_MODE_UNDEFINED)
                    }
                }
            }
        // The override windowing mode of DesktopWallpaper can be UNDEFINED on fullscreen-display
        // right after the first launch while its resolved windowing mode is FULLSCREEN. We here
        // it has the FULLSCREEN override windowing mode.
        desktopWallpaperActivityTokenProvider.getToken(displayId)?.let { token ->
            wct.setWindowingMode(token, WINDOWING_MODE_FULLSCREEN)
        }
        transitions.startTransition(TRANSIT_CHANGE, wct, /* handler= */ null)
    }

    // Do not directly use this method to check the state of desktop-first mode. Use
    // [isDisplayDesktopFirst] instead.
    private fun canDesktopFirstModeBeEnabledOnDefaultDisplay(): Boolean {
        if (FORCE_DESKTOP_FIRST_ON_DEFAULT_DISPLAY) {
            logW(
                "FORCE_DESKTOP_FIRST_ON_DEFAULT_DISPLAY is enabled. Forcing desktop-first for " +
                    " testing purposes."
            )
            return true
        }

        val isDefaultDisplayDesktopEligible = isDefaultDisplayDesktopEligible()
        logV(
            "canDesktopFirstModeBeEnabledOnDefaultDisplay: isDefaultDisplayDesktopEligible=%b",
            isDefaultDisplayDesktopEligible,
        )
        if (isDefaultDisplayDesktopEligible) {
            val isPcModeEnabled = isPcModeEnabled()
            logV("canDesktopFirstModeBeEnabledOnDefaultDisplay: isPcModeEnabled=%b", isPcModeEnabled)
            if (isPcModeEnabled) {
                return true
            }
            val isExtendedDisplayEnabled = isExtendedDisplayEnabled()
            val hasExternalDisplay = hasExternalDisplay()
            logV(
                "canDesktopFirstModeBeEnabledOnDefaultDisplay: isExtendedDisplayEnabled=%b" +
                    " hasExternalDisplay=%b",
                isExtendedDisplayEnabled,
                hasExternalDisplay,
            )
            if (isExtendedDisplayEnabled && hasExternalDisplay) {
                return true
            }
            val hasAnyTouchpadDevice = hasAnyTouchpadDevice()
            val hasAnyPhysicalKeyboardDevice = hasAnyPhysicalKeyboardDevice()
            logV(
                "canDesktopFirstModeBeEnabledOnDefaultDisplay: hasAnyTouchpadDevice=%b" +
                    " hasAnyPhysicalKeyboardDevice=%b",
                hasAnyTouchpadDevice,
                hasAnyPhysicalKeyboardDevice,
            )
            if (hasAnyTouchpadDevice && hasAnyPhysicalKeyboardDevice) {
                return true
            }
            if (Flags.enableDesktopFirstLaptopStateBugfix()) {
                logV(
                    "canDesktopFirstModeBeEnabledOnDefaultDisplay: isDesktopFirstDeviceState=%b",
                    isDesktopFirstDeviceState,
                )
                if (isDesktopFirstDeviceState) {
                    return true
                }
            }
        }
        return false
    }

    // Do not directly use this method to check the state of desktop-first mode. Use
    // [isDisplayDesktopFirst] instead.
    @VisibleForTesting
    fun getTargetWindowingModeForDefaultDisplay(): Int {
        if (canDesktopFirstModeBeEnabledOnDefaultDisplay()) {
            return DESKTOP_FIRST_DISPLAY_WINDOWING_MODE
        }

        return TOUCH_FIRST_DISPLAY_WINDOWING_MODE
    }

    private fun isExtendedDisplayEnabled(): Boolean {
        if (DesktopExperienceFlags.ENABLE_DISPLAY_CONTENT_MODE_MANAGEMENT.isTrue) {
            return rootTaskDisplayAreaOrganizer
                .getDisplayIds()
                .filter { it != DEFAULT_DISPLAY }
                .any { displayId -> desktopState.isDesktopModeSupportedOnDisplay(displayId) }
        }

        return 0 !=
            Settings.Global.getInt(
                context.contentResolver,
                DEVELOPMENT_FORCE_DESKTOP_MODE_ON_EXTERNAL_DISPLAYS,
                0,
            )
    }

    private fun hasExternalDisplay() =
        rootTaskDisplayAreaOrganizer.getDisplayIds().any { it != DEFAULT_DISPLAY }

    private fun hasAnyTouchpadDevice() =
        inputManager.inputDeviceIds.any { deviceId ->
            inputManager.getInputDevice(deviceId)?.let { device ->
                device.supportsSource(InputDevice.SOURCE_TOUCHPAD) && device.isEnabled()
            } ?: false
        }

    private fun hasAnyPhysicalKeyboardDevice() =
        inputManager.inputDeviceIds.any { deviceId ->
            inputManager.getInputDevice(deviceId)?.let { device ->
                !device.isVirtual() && device.isFullKeyboard() && device.isEnabled()
            } ?: false
        }

    private fun isDefaultDisplayDesktopEligible(): Boolean {
        return desktopState.isDesktopModeSupportedOnDisplay(DEFAULT_DISPLAY)
    }

    /** A freeform display alone does not activate a desk after the previous desktop was exited. */
    private fun activatePcModeDesk() {
        val controller = desktopTasksController.get().orElse(null) ?: return
        if (controller.isAnyDeskActive(DEFAULT_DISPLAY)) return
        controller.showDesktopApps(
            displayId = DEFAULT_DISPLAY,
            transitionSource = DesktopModeTransitionSource.UNKNOWN,
        )
    }

    private fun isPcModeEnabled(): Boolean =
        Settings.Global.getInt(context.contentResolver, PC_MODE_SETTING, 0) != 0

    /**
     * Keeps PC mode landscape while letting the tablet be flipped: follows the accelerometer but
     * only ever picks one of the two landscape rotations (the built-in display is portrait at
     * ROTATION_0).
     */
    private val pcModeLandscapeListener =
        object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation =
                    when (orientation) {
                        in 60..120 -> Surface.ROTATION_270 // left side up
                        in 240..300 -> Surface.ROTATION_90 // right side up
                        else -> return
                    }
                setPcModeUserRotation(rotation)
            }
        }

    private fun setPcModeUserRotation(rotation: Int) {
        val resolver = context.contentResolver
        val current =
            Settings.System.getStringForUser(
                resolver, Settings.System.USER_ROTATION, UserHandle.USER_CURRENT)
        if (current == rotation.toString()) return
        Settings.System.putStringForUser(
            resolver, Settings.System.USER_ROTATION, rotation.toString(), UserHandle.USER_CURRENT)
    }

    /**
     * PC mode always runs landscape. Entering saves the user's rotation settings first; leaving
     * puts back exactly what was there, deleting keys that did not exist before. Idempotent, so it
     * also repairs the lock after a reboot or when the toggle is changed from outside the tile.
     * Returns true when this call turned PC mode off.
     */
    private fun applyPcModeRotation(enabled: Boolean): Boolean {
        val resolver = context.contentResolver
        val saved = Settings.Global.getString(resolver, PC_MODE_PRIOR_SAVED) == "1"
        if (!enabled) pcModeLandscapeListener.disable()
        if (enabled) {
            if (!saved) {
                for (key in PC_MODE_ROTATION_KEYS) {
                    val prior =
                        Settings.System.getStringForUser(resolver, key, UserHandle.USER_CURRENT)
                    Settings.Global.putString(
                        resolver, PC_MODE_PRIOR_PREFIX + key, prior ?: ABSENT)
                }
                Settings.Global.putString(resolver, PC_MODE_PRIOR_SAVED, "1")
            }
            Settings.System.putStringForUser(
                resolver, Settings.System.ACCELEROMETER_ROTATION, "0", UserHandle.USER_CURRENT)
            // Stay in the current landscape if already there, otherwise start in the stand
            // position (front camera at the bottom); the listener flips it afterwards.
            val now =
                displayController.getDisplay(DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            setPcModeUserRotation(
                if (now == Surface.ROTATION_90 || now == Surface.ROTATION_270) now
                else Surface.ROTATION_270)
            if (pcModeLandscapeListener.canDetectOrientation()) pcModeLandscapeListener.enable()
            logV("PC mode on: rotation locked to landscape")
        } else if (!enabled && saved) {
            for (key in PC_MODE_ROTATION_KEYS) {
                val prior = Settings.Global.getString(resolver, PC_MODE_PRIOR_PREFIX + key)
                if (prior == null || prior == ABSENT) {
                    deleteSystemSetting(key)
                } else {
                    Settings.System.putStringForUser(resolver, key, prior, UserHandle.USER_CURRENT)
                }
                Settings.Global.putString(resolver, PC_MODE_PRIOR_PREFIX + key, null)
            }
            Settings.Global.putString(resolver, PC_MODE_PRIOR_SAVED, null)
            logV("PC mode off: rotation settings restored")
            return true
        }
        return false
    }

    /**
     * Leaving PC mode puts every window on the built-in display back to full screen, like ZUI.
     * Skipped while keyboard + touchpad (or another automatic rule) still keep the display
     * desktop-first. The most recently used window is moved last so it ends up on top.
     */
    private fun moveDesktopWindowsToFullscreen() {
        if (canDesktopFirstModeBeEnabledOnDefaultDisplay()) return
        val controller = desktopTasksController.get().orElse(null) ?: return
        shellTaskOrganizer
            .getRunningTasks(DEFAULT_DISPLAY)
            .filter {
                it.activityType == ACTIVITY_TYPE_STANDARD &&
                    it.windowingMode == WINDOWING_MODE_FREEFORM
            }
            .sortedBy { it.lastActiveTime }
            .forEach {
                logV("PC mode off: moving task %d to fullscreen", it.taskId)
                controller.moveToFullscreen(it.taskId, DesktopModeTransitionSource.UNKNOWN)
            }
    }

    /** Same provider call as `settings delete system <key>`. */
    private fun deleteSystemSetting(key: String) {
        val args = android.os.Bundle()
        args.putInt(Settings.CALL_METHOD_USER_KEY, UserHandle.USER_CURRENT)
        context.contentResolver.call(
            Settings.System.CONTENT_URI, Settings.CALL_METHOD_DELETE_SYSTEM, key, args)
    }

    // TODO(b/478792808): Remove suppression
    @SuppressWarnings("ProtoLogNonConstantFormat")
    private fun logV(msg: String, vararg arguments: Any?) {
        ProtoLog.v(WM_SHELL_DESKTOP_MODE, "%s: $msg", TAG, *arguments)
    }

    // TODO(b/478792808): Remove suppression
    @SuppressWarnings("ProtoLogNonConstantFormat")
    private fun logW(msg: String, vararg arguments: Any?) {
        ProtoLog.w(WM_SHELL_DESKTOP_MODE, "%s: $msg", TAG, *arguments)
    }

    private fun dump(originalWriter: PrintWriter, prefix: String) {
        if (!DesktopExperienceFlags.ENABLE_DISPLAY_WINDOWING_MODE_SWITCHING.isTrue) return

        val pw = IndentingPrintWriter(originalWriter, "  ", prefix)

        pw.println(TAG)
        pw.increaseIndent()
        pw.println(
            "targetWindowingModeForDefaultDisplay=" + getTargetWindowingModeForDefaultDisplay()
        )
        pw.println(
            "canDesktopFirstModeBeEnabledOnDefaultDisplay=" +
                canDesktopFirstModeBeEnabledOnDefaultDisplay()
        )
        pw.println("isDefaultDisplayDesktopEligible=" + isDefaultDisplayDesktopEligible())
        pw.println("isExtendedDisplayEnabled=" + isExtendedDisplayEnabled())
        pw.println("hasExternalDisplay=" + hasExternalDisplay())
        pw.println(
            "FORCE_DESKTOP_FIRST_ON_DEFAULT_DISPLAY=" + FORCE_DESKTOP_FIRST_ON_DEFAULT_DISPLAY
        )
        pw.println("isPcModeEnabled=" + isPcModeEnabled())
        pw.println("hasAnyTouchpadDevice=" + hasAnyTouchpadDevice())
        pw.println("hasAnyPhysicalKeyboardDevice=" + hasAnyPhysicalKeyboardDevice())
        if (Flags.enableDesktopFirstLaptopStateBugfix()) {
            pw.println("isDesktopFirstDeviceState=" + isDesktopFirstDeviceState)
        }

        pw.println("Current Desktop Display Modes:")
        pw.increaseIndent()
        rootTaskDisplayAreaOrganizer.displayIds.forEach { displayId ->
            val isDesktopFirst = rootTaskDisplayAreaOrganizer.isDisplayDesktopFirst(displayId)
            pw.println("Display#$displayId isDesktopFirst=$isDesktopFirst")
        }
    }

    companion object {
        private const val TAG = "DesktopDisplayModeController"

        /** Written by the "PC mode" QS tile (SystemUI PcModeTile). */
        const val PC_MODE_SETTING = "pc_mode_enabled"
        private const val PC_MODE_PRIOR_PREFIX = "pc_mode_prior_"
        private const val PC_MODE_PRIOR_SAVED = "pc_mode_prior_saved"
        private const val ABSENT = "__absent__"
        private val PC_MODE_ROTATION_KEYS =
            listOf(Settings.System.ACCELEROMETER_ROTATION, Settings.System.USER_ROTATION)
    }
}
