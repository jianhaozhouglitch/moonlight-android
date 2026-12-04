package com.limelight.binding.input.capture;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Surface;

import com.limelight.binding.input.TouchpadRotation;

import java.util.Locale;

/**
 * Handles touchpad device identification, automatic Samsung tablet keyboard cover orientation
 * detection, and scroll/coordinate axis transformation using {@link TouchpadRotation}
 * (0 = normal, 1 = 90 deg CCW, 2 = 180 deg, 3 = 270 deg CCW).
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

    /**
     * Resolves the effective {@link TouchpadRotation} index (0..3) for a touchpad event.
     * Any non-zero manual rotation configured in the in-game menu always takes precedence.
     * When manual rotation is 0 (normal) and {@code autoSamsungFix} is enabled, Samsung tablets
     * and official Samsung keyboard cover touchpads are automatically compensated according to
     * the current display rotation.
     */
    public static int resolveTouchpadRotation(
            int manualRotation,
            boolean autoSamsungFix,
            MotionEvent event,
            Context context,
            int displayRotation) {
        if (event == null) {
            return 0;
        }

        if (event.getPointerCount() > 0) {
            int toolType = event.getToolType(0);
            if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
                return 0;
            }
        }

        InputDevice device = event.getDevice();
        int deviceSources = device != null ? device.getSources() : 0;
        String deviceName = device != null ? device.getName() : null;
        int vendorId = device != null ? device.getVendorId() : 0;

        Configuration config = context.getResources().getConfiguration();
        boolean isTablet = config.smallestScreenWidthDp >= TABLET_MIN_SMALLEST_WIDTH_DP;

        return resolveTouchpadRotation(
                manualRotation,
                autoSamsungFix,
                isSamsungDevice(),
                isTablet,
                isGamepadDevice(deviceSources),
                isTouchpadDevice(event.getSource(), deviceSources, deviceName, vendorId),
                isSamsungOfficialTouchpadName(deviceName),
                displayRotation,
                config.orientation);
    }

    static int resolveTouchpadRotation(
            int manualRotation,
            boolean autoSamsungFix,
            boolean isSamsung,
            boolean isTablet,
            boolean isGamepad,
            boolean isTouchpad,
            boolean isSamsungTouchpadName,
            int displayRotation,
            int configOrientation) {
        if (isGamepad || !isTouchpad) {
            return 0;
        }

        int manual = TouchpadRotation.normalize(manualRotation);
        if (manual != 0) {
            return manual;
        }

        if (!autoSamsungFix) {
            return 0;
        }

        // Auto mode only applies to Samsung tablet / Samsung official keyboard cover touchpads,
        // leaving standalone USB/Bluetooth mice and non-Samsung devices untouched.
        if (!isSamsung || (!isTablet && !isSamsungTouchpadName)) {
            return 0;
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
                // rotated 90 deg CW. Counter-rotate 90 deg CCW (TouchpadRotation 1: x'=y, y'=-x).
                return 1;
            case Surface.ROTATION_180:
                // Upside-down -> 180 deg correction (TouchpadRotation 2: x'=-x, y'=-y).
                return 2;
            case Surface.ROTATION_270:
                // Reverse landscape -> 270 deg CCW / 90 deg CW (TouchpadRotation 3: x'=-y, y'=x).
                return 3;
            case Surface.ROTATION_0:
            default:
                return 0;
        }
    }

    /**
     * Transforms horizontal scroll (AXIS_HSCROLL, AXIS_VSCROLL) under relative pointer capture.
     * Android's RelativeModeGestureConverter emits (rawH, rawV) in the same sign convention
     * as raw touchpad (x, y). Rotating (rawH, rawV) with TouchpadRotation recovers physical
     * finger swipe (ux, uy), where +ux is right and +uy is down; Windows natural horizontal
     * scrolling expects -ux (positive HWHEEL scrolls right / moves content left).
     */
    public static float transformScrollH(float hScroll, float vScroll, int rotation) {
        int norm = TouchpadRotation.normalize(rotation);
        if (norm == 0) {
            return hScroll;
        }
        return -TouchpadRotation.x(hScroll, vScroll, norm);
    }

    /**
     * Transforms vertical scroll (AXIS_HSCROLL, AXIS_VSCROLL) under relative pointer capture.
     * Rotating (rawH, rawV) with TouchpadRotation recovers physical finger swipe +uy (down),
     * matching Windows natural vertical scrolling (positive WHEEL scrolls up / moves content down).
     */
    public static float transformScrollV(float hScroll, float vScroll, int rotation) {
        int norm = TouchpadRotation.normalize(rotation);
        if (norm == 0) {
            return vScroll;
        }
        return TouchpadRotation.y(hScroll, vScroll, norm);
    }

    public static float transformAbsoluteX(float x, float y, int xMax, int yMax, int rotation) {
        switch (TouchpadRotation.normalize(rotation)) {
            case 1:
                return y;
            case 2:
                return xMax - x;
            case 3:
                return yMax - y;
            default:
                return x;
        }
    }

    public static float transformAbsoluteY(float x, float y, int xMax, int yMax, int rotation) {
        switch (TouchpadRotation.normalize(rotation)) {
            case 1:
                return xMax - x;
            case 2:
                return yMax - y;
            case 3:
                return x;
            default:
                return y;
        }
    }

    public static boolean swapsDimensions(int rotation) {
        int norm = TouchpadRotation.normalize(rotation);
        return norm == 1 || norm == 3;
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
