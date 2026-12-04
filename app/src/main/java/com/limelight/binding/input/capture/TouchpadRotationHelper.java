package com.limelight.binding.input.capture;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Surface;

import com.limelight.preferences.PreferenceConfiguration.TouchpadRotation;

import java.util.Locale;

/**
 * Handles detection and coordinate/scroll axis transformation for touchpads whose
 * reported axes are rotated or swapped relative to the current display orientation
 * (e.g., Samsung Galaxy Tab Book Cover Keyboards under pointer capture).
 */
public final class TouchpadRotationHelper {
    private static final int SAMSUNG_VENDOR_ID = 0x04e8;
    private static final int TABLET_MIN_SMALLEST_WIDTH_DP = 500;

    private TouchpadRotationHelper() {}

    public static boolean isSamsungDevice() {
        return Build.MANUFACTURER != null && Build.MANUFACTURER.equalsIgnoreCase("samsung");
    }

    public static boolean isGamepadDevice(int deviceSources) {
        return (deviceSources & InputDevice.SOURCE_CLASS_JOYSTICK) != 0 ||
                (deviceSources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
    }

    public static boolean isSamsungOfficialTouchpadName(String deviceName) {
        if (deviceName == null) {
            return false;
        }
        String lowerName = deviceName.toLowerCase(Locale.ROOT);
        return lowerName.contains("sec_touchpad") ||
                lowerName.contains("book cover") ||
                lowerName.contains("keyboard cover") ||
                lowerName.contains("pogo");
    }

    public static boolean isTouchpadDevice(int eventSource, int deviceSources, String deviceName, int vendorId) {
        if (isGamepadDevice(deviceSources)) {
            return false;
        }

        // Direct touchpad / position-class event source
        if (eventSource == InputDevice.SOURCE_TOUCHPAD ||
                (eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0) {
            return true;
        }

        // On Android 17+ (One UI 9.0+), captured touchpads default to POINTER_CAPTURE_MODE_RELATIVE
        // and may emit SOURCE_MOUSE_RELATIVE / SOURCE_MOUSE events while the underlying InputDevice
        // still advertises SOURCE_TOUCHPAD.
        if ((deviceSources & InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD) {
            return true;
        }

        if (deviceName != null) {
            String lowerName = deviceName.toLowerCase(Locale.ROOT);
            if (lowerName.contains("touchpad") ||
                    lowerName.contains("trackpad") ||
                    lowerName.contains("book cover") ||
                    lowerName.contains("keyboard cover") ||
                    lowerName.contains("pogo")) {
                return true;
            }
        }

        // Fallback for Samsung keyboard cover combos that expose both keyboard and mouse/relative mouse
        // without setting SOURCE_TOUCHPAD (does not match standalone Bluetooth/USB mice).
        if (vendorId == SAMSUNG_VENDOR_ID &&
                (deviceSources & InputDevice.SOURCE_TOUCHSCREEN) != InputDevice.SOURCE_TOUCHSCREEN &&
                (deviceSources & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                ((deviceSources & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                        (deviceSources & InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE)) {
            return true;
        }

        return false;
    }

    public static boolean isTouchpadEvent(MotionEvent event) {
        if (event == null) {
            return false;
        }
        InputDevice device = event.getDevice();
        int deviceSources = device != null ? device.getSources() : 0;
        String deviceName = device != null ? device.getName() : null;
        int vendorId = device != null ? device.getVendorId() : 0;
        return isTouchpadDevice(event.getSource(), deviceSources, deviceName, vendorId);
    }

    public static TouchpadRotation resolveEffectiveRotation(
            TouchpadRotation configuredMode,
            MotionEvent event,
            Context context,
            int displayRotation) {
        if (configuredMode == null || configuredMode == TouchpadRotation.OFF || event == null) {
            return TouchpadRotation.OFF;
        }

        if (event.getPointerCount() > 0) {
            int toolType = event.getToolType(0);
            if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
                return TouchpadRotation.OFF;
            }
        }

        InputDevice device = event.getDevice();
        int deviceSources = device != null ? device.getSources() : 0;
        String deviceName = device != null ? device.getName() : null;
        int vendorId = device != null ? device.getVendorId() : 0;

        Configuration config = context.getResources().getConfiguration();
        boolean isTablet = config.smallestScreenWidthDp >= TABLET_MIN_SMALLEST_WIDTH_DP;

        return resolveEffectiveRotation(
                configuredMode,
                isSamsungDevice(),
                isTablet,
                isGamepadDevice(deviceSources),
                isTouchpadDevice(event.getSource(), deviceSources, deviceName, vendorId),
                isSamsungOfficialTouchpadName(deviceName),
                displayRotation,
                config.orientation);
    }

    static TouchpadRotation resolveEffectiveRotation(
            TouchpadRotation configuredMode,
            boolean isSamsung,
            boolean isTablet,
            boolean isGamepad,
            boolean isTouchpad,
            boolean isSamsungTouchpadName,
            int displayRotation,
            int configOrientation) {
        if (configuredMode == null || configuredMode == TouchpadRotation.OFF || isGamepad) {
            return TouchpadRotation.OFF;
        }

        if (configuredMode != TouchpadRotation.AUTO) {
            return configuredMode;
        }

        // Auto mode only applies to Samsung tablet / Samsung official keyboard cover touchpads,
        // leaving standalone USB/Bluetooth mice and non-Samsung devices untouched.
        if (!isSamsung || !isTouchpad || (!isTablet && !isSamsungTouchpadName)) {
            return TouchpadRotation.OFF;
        }

        // Determine whether the device's logical ROTATION_0 is landscape (typical on Galaxy Tab S
        // series whose underlying panel/touchpad coordinate space is offset by 90 degrees clockwise
        // relative to landscape when captured).
        boolean isLandscapeNatural =
                ((displayRotation == Surface.ROTATION_0 || displayRotation == Surface.ROTATION_180) &&
                        configOrientation == Configuration.ORIENTATION_LANDSCAPE) ||
                ((displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) &&
                        configOrientation == Configuration.ORIENTATION_PORTRAIT);

        int normalizedRotation = displayRotation & 3;
        int effectiveDisplayRotation = isLandscapeNatural ? ((normalizedRotation + 1) & 3) : normalizedRotation;

        switch (effectiveDisplayRotation) {
            case Surface.ROTATION_90:
                // Display is rotated 90 deg CCW from portrait baseline -> touchpad deltas appear
                // rotated 90 deg CW (left->up, right->down, up->right, down->left).
                // Counter-rotate 90 deg CCW (270 deg CW).
                return TouchpadRotation.ROTATE_270;
            case Surface.ROTATION_180:
                return TouchpadRotation.ROTATE_180;
            case Surface.ROTATION_270:
                // Reverse landscape -> counter-rotate 90 deg CW.
                return TouchpadRotation.ROTATE_90;
            case Surface.ROTATION_0:
            default:
                return TouchpadRotation.OFF;
        }
    }

    /**
     * Transforms relative pointer delta X in screen coordinates (+X right, +Y down).
     */
    public static float transformRelativeX(float dx, float dy, TouchpadRotation mode) {
        if (mode == null) {
            return dx;
        }
        switch (mode) {
            case ROTATE_90:
                return -dy;
            case ROTATE_180:
                return -dx;
            case ROTATE_270:
                return dy;
            case SWAP_XY:
                return dy;
            case OFF:
            case AUTO:
            default:
                return dx;
        }
    }

    /**
     * Transforms relative pointer delta Y in screen coordinates (+X right, +Y down).
     */
    public static float transformRelativeY(float dx, float dy, TouchpadRotation mode) {
        if (mode == null) {
            return dy;
        }
        switch (mode) {
            case ROTATE_90:
                return dx;
            case ROTATE_180:
                return -dy;
            case ROTATE_270:
                return -dx;
            case SWAP_XY:
                return dx;
            case OFF:
            case AUTO:
            default:
                return dy;
        }
    }

    /**
     * Transforms horizontal scroll (AXIS_HSCROLL: +H right, AXIS_VSCROLL: +V up).
     * Because VSCROLL has the opposite Y sign from screen coordinates, rotating by theta
     * maps (h, v) using the right-handed rotation matrix (identical for both natural and
     * traditional scrolling).
     */
    public static float transformScrollH(float hScroll, float vScroll, TouchpadRotation mode) {
        if (mode == null) {
            return hScroll;
        }
        switch (mode) {
            case ROTATE_90:
                return vScroll;
            case ROTATE_180:
                return -hScroll;
            case ROTATE_270:
                return -vScroll;
            case SWAP_XY:
                return -vScroll;
            case OFF:
            case AUTO:
            default:
                return hScroll;
        }
    }

    /**
     * Transforms vertical scroll (AXIS_HSCROLL: +H right, AXIS_VSCROLL: +V up).
     */
    public static float transformScrollV(float hScroll, float vScroll, TouchpadRotation mode) {
        if (mode == null) {
            return vScroll;
        }
        switch (mode) {
            case ROTATE_90:
                return -hScroll;
            case ROTATE_180:
                return -vScroll;
            case ROTATE_270:
                return hScroll;
            case SWAP_XY:
                return -hScroll;
            case OFF:
            case AUTO:
            default:
                return vScroll;
        }
    }

    public static float transformAbsoluteX(float x, float y, int xMax, int yMax, TouchpadRotation mode) {
        if (mode == null) {
            return x;
        }
        switch (mode) {
            case ROTATE_90:
                return yMax - y;
            case ROTATE_180:
                return xMax - x;
            case ROTATE_270:
                return y;
            case SWAP_XY:
                return y;
            case OFF:
            case AUTO:
            default:
                return x;
        }
    }

    public static float transformAbsoluteY(float x, float y, int xMax, int yMax, TouchpadRotation mode) {
        if (mode == null) {
            return y;
        }
        switch (mode) {
            case ROTATE_90:
                return x;
            case ROTATE_180:
                return yMax - y;
            case ROTATE_270:
                return xMax - x;
            case SWAP_XY:
                return x;
            case OFF:
            case AUTO:
            default:
                return y;
        }
    }

    public static boolean swapsDimensions(TouchpadRotation mode) {
        return mode == TouchpadRotation.ROTATE_90 ||
                mode == TouchpadRotation.ROTATE_270 ||
                mode == TouchpadRotation.SWAP_XY;
    }

    public static short clampToShort(float value) {
        if (value > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (value < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) value;
    }
}
