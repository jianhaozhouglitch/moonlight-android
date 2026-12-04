package com.limelight.binding.input.capture;

import android.content.res.Configuration;
import android.view.InputDevice;
import android.view.Surface;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TouchpadRotationHelperTest {
    private static final int SAMSUNG_VENDOR_ID = 0x04e8;

    @Test
    public void detectsSamsungPogoTouchpadUnderRelativeCapture() {
        int pogoSources = InputDevice.SOURCE_MOUSE | InputDevice.SOURCE_TOUCHPAD;
        assertTrue(TouchpadRotationHelper.isTouchpadDevice(
                InputDevice.SOURCE_MOUSE_RELATIVE, pogoSources, "sec_touchpad_pogo", SAMSUNG_VENDOR_ID));
        assertTrue(TouchpadRotationHelper.isTouchpadDevice(
                InputDevice.SOURCE_TOUCHPAD, pogoSources, "sec_touchpad_pogo", SAMSUNG_VENDOR_ID));
    }

    @Test
    public void excludesStandaloneMiceAndGamepads() {
        assertFalse(TouchpadRotationHelper.isTouchpadDevice(
                InputDevice.SOURCE_MOUSE_RELATIVE, InputDevice.SOURCE_MOUSE, "Logitech MX Master 3S", 0x046d));
        assertFalse(TouchpadRotationHelper.isTouchpadDevice(
                InputDevice.SOURCE_MOUSE_RELATIVE, InputDevice.SOURCE_MOUSE, "Samsung Bluetooth Mouse", SAMSUNG_VENDOR_ID));
        assertFalse(TouchpadRotationHelper.isTouchpadDevice(
                InputDevice.SOURCE_TOUCHPAD,
                InputDevice.SOURCE_TOUCHPAD | InputDevice.SOURCE_GAMEPAD,
                "Wireless Controller Touchpad", 0x054c));
        assertFalse(TouchpadRotationHelper.isTouchpadDevice(
                InputDevice.SOURCE_TOUCHPAD,
                InputDevice.SOURCE_TOUCHPAD | InputDevice.SOURCE_JOYSTICK,
                "DualSense Touchpad", 0x054c));
    }

    @Test
    public void keyboardSourceDoesNotFalselyTriggerGamepadDetection() {
        // SOURCE_KEYBOARD and SOURCE_GAMEPAD share SOURCE_CLASS_BUTTON (0x01);
        // exact bitmask check must not treat a keyboard+touchpad combo as a gamepad.
        int comboSources = InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_MOUSE | InputDevice.SOURCE_TOUCHPAD;
        assertFalse(TouchpadRotationHelper.isGamepadDevice(comboSources));
        assertTrue(TouchpadRotationHelper.isTouchpadDevice(
                InputDevice.SOURCE_MOUSE_RELATIVE, comboSources, "Samsung Book Cover Keyboard", SAMSUNG_VENDOR_ID));
    }

    @Test
    public void autoDetectsSamsungGalaxyTabLandscapeAndReverseLandscape() {
        // Landscape-natural Galaxy Tab S9+ in normal landscape (ROTATION_0 + ORIENTATION_LANDSCAPE)
        assertEquals(1, TouchpadRotationHelper.resolveTouchpadRotation(
                0, true, true, true, false, true, true,
                Surface.ROTATION_0, Configuration.ORIENTATION_LANDSCAPE));

        // Reverse landscape (ROTATION_180 + ORIENTATION_LANDSCAPE)
        assertEquals(3, TouchpadRotationHelper.resolveTouchpadRotation(
                0, true, true, true, false, true, true,
                Surface.ROTATION_180, Configuration.ORIENTATION_LANDSCAPE));

        // Portrait-natural tablet rotated into landscape (ROTATION_90 + ORIENTATION_LANDSCAPE)
        assertEquals(1, TouchpadRotationHelper.resolveTouchpadRotation(
                0, true, true, true, false, true, true,
                Surface.ROTATION_90, Configuration.ORIENTATION_LANDSCAPE));
    }

    @Test
    public void manualRotationOverridesAutoAndNonSamsungRemainsUnchanged() {
        // Manual choice wins even on non-Samsung devices or with auto disabled
        assertEquals(2, TouchpadRotationHelper.resolveTouchpadRotation(
                2, false, false, false, false, true, false,
                Surface.ROTATION_0, Configuration.ORIENTATION_LANDSCAPE));

        // Auto disabled returns 0 when manual is 0
        assertEquals(0, TouchpadRotationHelper.resolveTouchpadRotation(
                0, false, true, true, false, true, true,
                Surface.ROTATION_0, Configuration.ORIENTATION_LANDSCAPE));

        // Non-Samsung tablet returns 0 in auto mode
        assertEquals(0, TouchpadRotationHelper.resolveTouchpadRotation(
                0, true, false, true, false, true, false,
                Surface.ROTATION_0, Configuration.ORIENTATION_LANDSCAPE));
    }

    @Test
    public void transformsRelativeModeTwoFingerScrollForSamsungTabLandscape() {
        // Real-device verified on Tab S9+ (rotation = 1 -> 90 deg CCW):
        // Two-finger swipe down emits raw (h=-1, v=0) -> natural vertical scroll +1 (content down)
        assertEquals(0f, TouchpadRotationHelper.transformScrollH(-1f, 0f, 1), 1e-5f);
        assertEquals(1f, TouchpadRotationHelper.transformScrollV(-1f, 0f, 1), 1e-5f);

        // Two-finger swipe up emits raw (h=+1, v=0) -> natural vertical scroll -1 (content up)
        assertEquals(0f, TouchpadRotationHelper.transformScrollH(1f, 0f, 1), 1e-5f);
        assertEquals(-1f, TouchpadRotationHelper.transformScrollV(1f, 0f, 1), 1e-5f);

        // Two-finger swipe right emits raw (h=0, v=+1) -> natural horizontal scroll -1 (content right)
        assertEquals(-1f, TouchpadRotationHelper.transformScrollH(0f, 1f, 1), 1e-5f);
        assertEquals(0f, TouchpadRotationHelper.transformScrollV(0f, 1f, 1), 1e-5f);

        // Two-finger swipe left emits raw (h=0, v=-1) -> natural horizontal scroll +1 (content left)
        assertEquals(1f, TouchpadRotationHelper.transformScrollH(0f, -1f, 1), 1e-5f);
        assertEquals(0f, TouchpadRotationHelper.transformScrollV(0f, -1f, 1), 1e-5f);

        // Rotation 0 preserves raw scroll unchanged
        assertEquals(2.5f, TouchpadRotationHelper.transformScrollH(2.5f, -3.5f, 0), 1e-5f);
        assertEquals(-3.5f, TouchpadRotationHelper.transformScrollV(2.5f, -3.5f, 0), 1e-5f);
    }

    @Test
    public void transformsAbsoluteCoordinatesAndClampsShort() {
        assertEquals(200f, TouchpadRotationHelper.transformAbsoluteX(100f, 200f, 819, 1559, 1), 1e-5f);
        assertEquals(719f, TouchpadRotationHelper.transformAbsoluteY(100f, 200f, 819, 1559, 1), 1e-5f);
        assertTrue(TouchpadRotationHelper.swapsDimensions(1));
        assertFalse(TouchpadRotationHelper.swapsDimensions(2));
        assertTrue(TouchpadRotationHelper.swapsDimensions(3));
        assertEquals(Short.MAX_VALUE, TouchpadRotationHelper.clampToShort(99999f));
        assertEquals(Short.MIN_VALUE, TouchpadRotationHelper.clampToShort(-99999f));
    }
}
