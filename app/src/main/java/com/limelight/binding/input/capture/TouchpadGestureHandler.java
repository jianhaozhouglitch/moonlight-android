package com.limelight.binding.input.capture;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.MotionEvent;

import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.preferences.PreferenceConfiguration.TouchpadAcceleration;
import com.limelight.preferences.PreferenceConfiguration.TouchpadRotation;

/**
 * Multi-touch gesture recognizer for captured raw physical touchpads (SOURCE_TOUCHPAD under
 * POINTER_CAPTURE_MODE_ABSOLUTE on Android 17+ or native pointer capture on Android 8-16).
 *
 * Supports:
 * - Single-finger pointer movement with configurable speed/acceleration and sub-pixel accumulation
 * - Single-finger tap-to-click and double-tap-and-drag
 * - Two-finger tap for right-click
 * - Two-finger parallel natural scrolling (vertical and horizontal)
 * - Two-finger stepless pinch/spread zoom mapped to Ctrl + High-Res Mouse Wheel
 * - Three-finger Windows gestures (Task View, Show Desktop, continuous Alt+Tab app switching, Search)
 * - Four-finger Windows gestures (Switch Virtual Desktops, Task View, Show Desktop, Notification Center)
 * - Physical clickpad press-and-drag without spurious tap clicks
 */
public class TouchpadGestureHandler {
    public enum WindowsGesture {
        TASK_VIEW,
        SHOW_DESKTOP,
        SEARCH,
        NOTIFICATION_CENTER,
        VIRTUAL_DESKTOP_PREV,
        VIRTUAL_DESKTOP_NEXT
    }

    public interface Callbacks {
        void onPointerMove(short deltaX, short deltaY);
        void onMouseButtonDown(byte button);
        void onMouseButtonUp(byte button);
        void onScroll(short vScrollDelta, short hScrollDelta);
        void onPinchZoom(short wheelDelta);
        void onPinchEnd();
        default void onWindowsGesture(WindowsGesture gesture) {}
        default void onAppSwitchStep(boolean forward) {}
        default void onAppSwitchEnd() {}
        default void onPtpFrame(int deviceWidthMmX10, int deviceHeightMmX10, TouchpadBridgeClient.Contact[] contacts, int count) {}
        default void onPtpReset() {}
    }

    enum State {
        IDLE,
        ONE_FINGER_UNDECIDED,
        ONE_FINGER_MOVE,
        TAP_DRAG,
        TWO_FINGER_UNDECIDED,
        TWO_FINGER_SCROLL,
        TWO_FINGER_PINCH,
        THREE_FINGER_UNDECIDED,
        THREE_FINGER_APP_SWITCH,
        FOUR_FINGER_UNDECIDED,
        NATIVE_PTP_PASSTHROUGH,
        WAIT_ALL_UP
    }

    // Physical millimeter thresholds (device-independent across touchpad sizes)
    private static final float DEFAULT_TOUCHPAD_WIDTH_MM = 90.0f;
    private static final float DEFAULT_TOUCHPAD_FALLBACK_SURFACE_MM = 120.0f;
    private static final float MOVE_THRESHOLD_MM = 1.4f;
    private static final float TAP_MAX_MOVE_MM = 2.5f;
    private static final long SINGLE_TAP_MAX_DURATION_MS = 220L;
    private static final long DOUBLE_TAP_WINDOW_MS = 240L;
    private static final long TWO_FINGER_TAP_MAX_DURATION_MS = 260L;
    private static final float TWO_FINGER_TAP_MAX_MOVE_MM = 3.5f;
    private static final long TAP_CLICK_RELEASE_DELAY_MS = 50L;

    // Two-finger gesture classification thresholds
    private static final float SCROLL_START_PAN_MM = 2.0f;
    private static final float PINCH_START_DELTA_MM = 2.0f;
    private static final float PINCH_MIN_INITIAL_DIST_MM = 4.0f;
    private static final float PINCH_MIN_ACTIVE_DIST_MM = 3.0f;

    // Three- and four-finger Windows gesture thresholds
    private static final float MULTI_FINGER_SWIPE_THRESHOLD_MM = 7.0f;
    private static final float MULTI_FINGER_SWIPE_AXIS_RATIO = 1.25f;
    private static final float APP_SWITCH_STEP_MM = 10.0f;
    private static final float MULTI_FINGER_TAP_MAX_MOVE_MM = 5.0f;
    private static final long MULTI_FINGER_TAP_MAX_DURATION_MS = 320L;
    private static final float SYSTEM_SWIPE_THRESHOLD_PX = 60.0f;
    private static final float SYSTEM_APP_SWITCH_STEP_PX = 85.0f;
    // Android 14+ (API 34) MotionEvent values for multi-finger touchpad swipes (unexposed in public SDK)
    public static final int CLASSIFICATION_MULTI_FINGER_SWIPE = 4;
    private static final int AXIS_GESTURE_SWIPE_FINGER_COUNT = 53;

    // Pointer acceleration curve (counts per mm of finger travel at 100% pointer speed)
    private static final float MIN_DT_SEC = 0.004f;
    private static final float MAX_DT_SEC = 0.050f;
    private static final long SPEED_RESET_GAP_MS = 80L;
    private static final float SPEED_EMA_ALPHA = 0.35f;
    private static final float SLOW_SPEED_MM_S = 20.0f;
    private static final float MED_SPEED_MM_S = 140.0f;
    private static final float FAST_SPEED_MM_S = 360.0f;
    private static final float BASE_GAIN_SLOW = 7.5f;

    // Scroll & Pinch tuning (high-res wheel units, 120 = 1 standard mouse wheel detent)
    private static final float SCROLL_GAIN_UNITS_PER_MM = 24.0f;
    private static final float SCROLL_AXIS_DOMINANCE_RATIO = 2.5f;
    private static final float PINCH_ZOOM_SENSITIVITY = 750.0f;

    private final Callbacks callbacks;
    private final Handler handler;

    private float pointerSpeedScale = 1.0f;
    private TouchpadAcceleration accelerationMode = TouchpadAcceleration.LOW;
    private boolean pinchZoomEnabled = true;
    private boolean windowsGesturesEnabled = true;
    private volatile boolean nativePtpActive = false;
    private float smoothedSpeedMmPerSec = -1.0f;

    private State state = State.IDLE;
    private int maxPointerCount = 0;
    private boolean physicalButtonPressed = false;
    private boolean currentPhysicalButtonDown = false;
    private boolean twoFingerDragMoved = false;
    private long gestureStartTime = 0L;
    private long lastEventTime = 0L;
    private long lastSingleTapUpTime = 0L;
    private float systemPinchAccum = 0f;
    private boolean systemPinchActive = false;
    private float systemSwipeAccumX = 0f;
    private float systemSwipeAccumY = 0f;
    private int systemSwipeFingers = 0;
    private boolean systemSwipeTriggered = false;
    private boolean systemAppSwitchActive = false;

    // Single-finger tracking (rotated mm space)
    private int primaryPointerId = -1;
    private float startX0, startY0;
    private float lastX0, lastY0;
    private float totalMoveMm = 0f;
    private float moveAccumX = 0f;
    private float moveAccumY = 0f;

    // Two-finger tracking (rotated mm space)
    private int secondPointerId = -1;
    private float startX1, startY1;
    private float lastX1, lastY1;
    private float startMidX, startMidY;
    private float lastMidX, lastMidY;
    private float startPinchDist = 0f;
    private float lastPinchDist = 0f;
    private float scrollAccumV = 0f;
    private float scrollAccumH = 0f;
    private float pinchAccum = 0f;

    // Three- and four-finger centroid tracking (rotated mm space)
    private float multiStartX = 0f;
    private float multiStartY = 0f;
    private float multiLastX = 0f;
    private float multiLastY = 0f;
    private float multiMaxMoveMm = 0f;
    private float appSwitchAccumX = 0f;

    // Native Precision Touchpad (PTP) pass-through contact tracking
    private static final int MAX_PTP_CONTACTS = 5;
    private final int[] ptpTrackedIds = new int[MAX_PTP_CONTACTS];
    private final int[] ptpTrackedLastX = new int[MAX_PTP_CONTACTS];
    private final int[] ptpTrackedLastY = new int[MAX_PTP_CONTACTS];
    private int ptpTrackedCount = 0;

    private boolean syntheticLeftTapDown = false;
    private boolean syntheticRightTapDown = false;

    private final Runnable releaseLeftTapRunnable = new Runnable() {
        @Override
        public void run() {
            if (syntheticLeftTapDown) {
                syntheticLeftTapDown = false;
                callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
            }
        }
    };

    private final Runnable releaseRightTapRunnable = new Runnable() {
        @Override
        public void run() {
            if (syntheticRightTapDown) {
                syntheticRightTapDown = false;
                callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
            }
        }
    };

    public TouchpadGestureHandler(Callbacks callbacks) {
        this(callbacks, new Handler(Looper.getMainLooper()));
    }

    public TouchpadGestureHandler(Callbacks callbacks, int pointerSpeedPercent, TouchpadAcceleration accelerationMode) {
        this(callbacks, new Handler(Looper.getMainLooper()));
        setPointerConfig(pointerSpeedPercent, accelerationMode);
    }

    // Package-private constructor for unit tests without Android Looper
    TouchpadGestureHandler(Callbacks callbacks, Handler handler) {
        this.callbacks = callbacks;
        this.handler = handler;
    }

    public void setPointerConfig(int pointerSpeedPercent, TouchpadAcceleration accelerationMode) {
        int clampedPercent = Math.max(20, Math.min(200, pointerSpeedPercent));
        this.pointerSpeedScale = clampedPercent / 100.0f;
        this.accelerationMode = accelerationMode != null ? accelerationMode : TouchpadAcceleration.LOW;
    }

    public void setGestureFeatures(boolean pinchZoomEnabled, boolean windowsGesturesEnabled) {
        this.pinchZoomEnabled = pinchZoomEnabled;
        this.windowsGesturesEnabled = windowsGesturesEnabled;
    }

    public void setNativePtpActive(boolean active) {
        this.nativePtpActive = active;
    }

    public boolean isNativePtpActive() {
        return nativePtpActive;
    }

    public State getState() {
        return state;
    }

    public void reset() {
        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (state == State.TWO_FINGER_PINCH || systemPinchActive) {
            callbacks.onPinchEnd();
        }
        if (state == State.THREE_FINGER_APP_SWITCH || systemAppSwitchActive) {
            callbacks.onAppSwitchEnd();
        }
        if (state == State.NATIVE_PTP_PASSTHROUGH || ptpTrackedCount > 0) {
            ptpTrackedCount = 0;
            callbacks.onPtpReset();
        }
        if (handler != null) {
            handler.removeCallbacks(releaseLeftTapRunnable);
            handler.removeCallbacks(releaseRightTapRunnable);
        }
        if (syntheticLeftTapDown) {
            syntheticLeftTapDown = false;
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (syntheticRightTapDown) {
            syntheticRightTapDown = false;
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
        }

        state = State.IDLE;
        maxPointerCount = 0;
        physicalButtonPressed = false;
        currentPhysicalButtonDown = false;
        twoFingerDragMoved = false;
        primaryPointerId = -1;
        secondPointerId = -1;
        totalMoveMm = 0f;
        moveAccumX = 0f;
        moveAccumY = 0f;
        scrollAccumV = 0f;
        scrollAccumH = 0f;
        pinchAccum = 0f;
        multiStartX = 0f;
        multiStartY = 0f;
        multiLastX = 0f;
        multiLastY = 0f;
        multiMaxMoveMm = 0f;
        appSwitchAccumX = 0f;
        systemPinchAccum = 0f;
        systemPinchActive = false;
        systemSwipeAccumX = 0f;
        systemSwipeAccumY = 0f;
        systemSwipeFingers = 0;
        systemSwipeTriggered = false;
        systemAppSwitchActive = false;
        smoothedSpeedMmPerSec = -1.0f;
    }

    /**
     * Fallback handler for Android 14+ system-classified touchpad pinch events
     * (e.g. uncaptured touchpads in DeX or ChromeOS that emit CLASSIFICATION_PINCH).
     */
    public boolean handleSystemPinchEvent(MotionEvent event) {
        if (!pinchZoomEnabled || event == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false;
        }
        if (event.getClassification() != MotionEvent.CLASSIFICATION_PINCH) {
            return false;
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (systemPinchActive) {
                systemPinchActive = false;
                systemPinchAccum = 0f;
                callbacks.onPinchEnd();
            }
            return true;
        }
        float scaleFactor = event.getAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR);
        if (scaleFactor > 0f && scaleFactor != 1.0f) {
            systemPinchActive = true;
            double logScale = Math.log(scaleFactor);
            systemPinchAccum += (float) (logScale * PINCH_ZOOM_SENSITIVITY);
            short wheelDelta = TouchpadRotationHelper.clampToShort(systemPinchAccum);
            if (wheelDelta != 0) {
                systemPinchAccum -= wheelDelta;
                callbacks.onPinchZoom(wheelDelta);
            }
        }
        return true;
    }

    /**
     * Fallback handler for Android 14+ system-classified 3-finger / 4-finger touchpad swipes
     * (e.g. uncaptured touchpads emitting CLASSIFICATION_MULTI_FINGER_SWIPE).
     */
    public boolean handleSystemMultiFingerSwipeEvent(MotionEvent event, TouchpadRotation rotationMode) {
        if (!windowsGesturesEnabled || event == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false;
        }
        if (event.getClassification() != CLASSIFICATION_MULTI_FINGER_SWIPE) {
            return false;
        }

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (systemAppSwitchActive) {
                systemAppSwitchActive = false;
                callbacks.onAppSwitchEnd();
            }
            systemSwipeAccumX = 0f;
            systemSwipeAccumY = 0f;
            systemSwipeFingers = 0;
            systemSwipeTriggered = false;
            return true;
        }

        int fingerCount = Math.round(event.getAxisValue(AXIS_GESTURE_SWIPE_FINGER_COUNT));
        if (fingerCount != 3 && fingerCount != 4) {
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN || systemSwipeFingers != fingerCount) {
            if (systemAppSwitchActive) {
                systemAppSwitchActive = false;
                callbacks.onAppSwitchEnd();
            }
            systemSwipeFingers = fingerCount;
            systemSwipeAccumX = 0f;
            systemSwipeAccumY = 0f;
            systemSwipeTriggered = false;
        }

        float rawDx = event.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET);
        float rawDy = event.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET);
        float dx = TouchpadRotationHelper.transformRelativeX(rawDx, rawDy, rotationMode);
        float dy = TouchpadRotationHelper.transformRelativeY(rawDx, rawDy, rotationMode);
        systemSwipeAccumX += dx;
        systemSwipeAccumY += dy;

        if (systemAppSwitchActive) {
            while (systemSwipeAccumX >= SYSTEM_APP_SWITCH_STEP_PX) {
                systemSwipeAccumX -= SYSTEM_APP_SWITCH_STEP_PX;
                callbacks.onAppSwitchStep(true);
            }
            while (systemSwipeAccumX <= -SYSTEM_APP_SWITCH_STEP_PX) {
                systemSwipeAccumX += SYSTEM_APP_SWITCH_STEP_PX;
                callbacks.onAppSwitchStep(false);
            }
            return true;
        }

        if (systemSwipeTriggered) {
            return true;
        }

        float absX = Math.abs(systemSwipeAccumX);
        float absY = Math.abs(systemSwipeAccumY);
        if (absY >= SYSTEM_SWIPE_THRESHOLD_PX && absY >= absX * MULTI_FINGER_SWIPE_AXIS_RATIO) {
            systemSwipeTriggered = true;
            callbacks.onWindowsGesture(systemSwipeAccumY < 0f ? WindowsGesture.TASK_VIEW : WindowsGesture.SHOW_DESKTOP);
        } else if (absX >= SYSTEM_SWIPE_THRESHOLD_PX && absX >= absY * MULTI_FINGER_SWIPE_AXIS_RATIO) {
            if (fingerCount == 3) {
                systemAppSwitchActive = true;
                boolean forward = systemSwipeAccumX > 0f;
                systemSwipeAccumX = 0f;
                callbacks.onAppSwitchStep(forward);
            } else {
                systemSwipeTriggered = true;
                callbacks.onWindowsGesture(systemSwipeAccumX < 0f
                        ? WindowsGesture.VIRTUAL_DESKTOP_NEXT
                        : WindowsGesture.VIRTUAL_DESKTOP_PREV);
            }
        }
        return true;
    }

    public boolean handleMotionEvent(MotionEvent event, TouchpadRotation rotationMode) {
        if (event == null || event.getPointerCount() == 0) {
            return false;
        }

        int buttonState = event.getButtonState();
        boolean hasPhysicalButton = (buttonState & (MotionEvent.BUTTON_PRIMARY |
                MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_TERTIARY)) != 0;
        currentPhysicalButtonDown = hasPhysicalButton;
        if (hasPhysicalButton) {
            physicalButtonPressed = true;
            cancelPendingTapRelease();
        }

        float resX = getAxisResolution(event, MotionEvent.AXIS_X);
        float resY = getAxisResolution(event, MotionEvent.AXIS_Y);
        int action = event.getActionMasked();

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                int id0 = event.getPointerId(0);
                float x0 = toRotatedMmX(event.getX(0), event.getY(0), resX, resY, rotationMode);
                float y0 = toRotatedMmY(event.getX(0), event.getY(0), resX, resY, rotationMode);
                onPrimaryDown(id0, x0, y0, event.getEventTime(), hasPhysicalButton);
                return true;
            }

            case MotionEvent.ACTION_POINTER_DOWN: {
                int pointerCount = event.getPointerCount();
                if (pointerCount >= 2 &&
                        (state == State.NATIVE_PTP_PASSTHROUGH ||
                                (nativePtpActive && !currentPhysicalButtonDown && state != State.WAIT_ALL_UP))) {
                    dispatchPtpDownOrMove(event, resX, resY, rotationMode, true);
                    return true;
                }
                if (pointerCount == 2) {
                    int id0 = event.getPointerId(0);
                    int id1 = event.getPointerId(1);
                    float x0 = toRotatedMmX(event.getX(0), event.getY(0), resX, resY, rotationMode);
                    float y0 = toRotatedMmY(event.getX(0), event.getY(0), resX, resY, rotationMode);
                    float x1 = toRotatedMmX(event.getX(1), event.getY(1), resX, resY, rotationMode);
                    float y1 = toRotatedMmY(event.getX(1), event.getY(1), resX, resY, rotationMode);
                    onTwoFingersDown(id0, x0, y0, id1, x1, y1, event.getEventTime());
                } else if (pointerCount == 3) {
                    float midX = computeCentroidMmX(event, 3, resX, resY, rotationMode);
                    float midY = computeCentroidMmY(event, 3, resX, resY, rotationMode);
                    onThreeFingersDown(midX, midY, event.getEventTime());
                } else if (pointerCount == 4) {
                    float midX = computeCentroidMmX(event, 4, resX, resY, rotationMode);
                    float midY = computeCentroidMmY(event, 4, resY, resY, rotationMode);
                    onFourFingersDown(midX, midY, event.getEventTime());
                } else if (pointerCount >= 5) {
                    onFiveOrMoreFingers();
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (state == State.NATIVE_PTP_PASSTHROUGH) {
                    dispatchPtpDownOrMove(event, resX, resY, rotationMode, false);
                    return true;
                }
                int historySize = event.getHistorySize();
                int pointerCount = event.getPointerCount();
                if (pointerCount == 1) {
                    int id0 = event.getPointerId(0);
                    for (int h = 0; h < historySize; h++) {
                        float hx = toRotatedMmX(event.getHistoricalX(0, h), event.getHistoricalY(0, h), resX, resY, rotationMode);
                        float hy = toRotatedMmY(event.getHistoricalX(0, h), event.getHistoricalY(0, h), resX, resY, rotationMode);
                        onSingleFingerMove(id0, hx, hy, event.getHistoricalEventTime(h));
                    }
                    float x0 = toRotatedMmX(event.getX(0), event.getY(0), resX, resY, rotationMode);
                    float y0 = toRotatedMmY(event.getX(0), event.getY(0), resX, resY, rotationMode);
                    onSingleFingerMove(id0, x0, y0, event.getEventTime());
                } else if (pointerCount == 2) {
                    int idx0 = event.findPointerIndex(primaryPointerId);
                    int idx1 = event.findPointerIndex(secondPointerId);
                    if (idx0 < 0 || idx1 < 0) {
                        idx0 = 0;
                        idx1 = 1;
                        primaryPointerId = event.getPointerId(0);
                        secondPointerId = event.getPointerId(1);
                    }
                    for (int h = 0; h < historySize; h++) {
                        float hx0 = toRotatedMmX(event.getHistoricalX(idx0, h), event.getHistoricalY(idx0, h), resX, resY, rotationMode);
                        float hy0 = toRotatedMmY(event.getHistoricalX(idx0, h), event.getHistoricalY(idx0, h), resX, resY, rotationMode);
                        float hx1 = toRotatedMmX(event.getHistoricalX(idx1, h), event.getHistoricalY(idx1, h), resX, resY, rotationMode);
                        float hy1 = toRotatedMmY(event.getHistoricalX(idx1, h), event.getHistoricalY(idx1, h), resX, resY, rotationMode);
                        onTwoFingerMove(hx0, hy0, hx1, hy1, event.getHistoricalEventTime(h));
                    }
                    float x0 = toRotatedMmX(event.getX(idx0), event.getY(idx0), resX, resY, rotationMode);
                    float y0 = toRotatedMmY(event.getX(idx0), event.getY(idx0), resX, resY, rotationMode);
                    float x1 = toRotatedMmX(event.getX(idx1), event.getY(idx1), resX, resY, rotationMode);
                    float y1 = toRotatedMmY(event.getX(idx1), event.getY(idx1), resX, resY, rotationMode);
                    onTwoFingerMove(x0, y0, x1, y1, event.getEventTime());
                } else if (pointerCount == 3 || pointerCount == 4) {
                    float midX = computeCentroidMmX(event, pointerCount, resX, resY, rotationMode);
                    float midY = computeCentroidMmY(event, pointerCount, resX, resY, rotationMode);
                    onMultiFingerMove(pointerCount, midX, midY, event.getEventTime());
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                if (state == State.NATIVE_PTP_PASSTHROUGH) {
                    dispatchPtpPointerUp(event, resX, resY, rotationMode);
                    return true;
                }
                int remainingCount = event.getPointerCount() - 1;
                onPointerUp(remainingCount, event.getEventTime());
                return true;
            }

            case MotionEvent.ACTION_UP: {
                if (state == State.NATIVE_PTP_PASSTHROUGH) {
                    dispatchPtpAllUp(event, resX, resY, rotationMode);
                    return true;
                }
                onAllPointersUp(event.getEventTime());
                return true;
            }

            case MotionEvent.ACTION_CANCEL: {
                reset();
                return true;
            }

            default:
                // Button press/release or hover events on SOURCE_TOUCHPAD:
                // Let Game.java handle buttonState diffs as usual.
                return true;
        }
    }

    // ---- Pure state-machine methods (unit-testable without MotionEvent) ----

    private void dispatchPtpDownOrMove(MotionEvent event, float resX, float resY, TouchpadRotation rotationMode, boolean isPointerDown) {
        float[] dims = computeSurfaceDims(event, resX, resY, rotationMode);
        float rawMinX = dims[0];
        float rawMinY = dims[1];
        float rawWidthMm = dims[2];
        float rawHeightMm = dims[3];
        float effWidthMm = dims[4];
        float effHeightMm = dims[5];

        int count = Math.min(event.getPointerCount(), MAX_PTP_CONTACTS);
        int[] ids = new int[count];
        int[] xs = new int[count];
        int[] ys = new int[count];
        for (int i = 0; i < count; i++) {
            ids[i] = event.getPointerId(i);
            float xMm = clamp((event.getX(i) - rawMinX) / resX, 0f, rawWidthMm);
            float yMm = clamp((event.getY(i) - rawMinY) / resY, 0f, rawHeightMm);
            float rx = toRotatedSurfaceMmX(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
            float ry = toRotatedSurfaceMmY(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
            xs[i] = Math.round(clamp(rx, 0f, effWidthMm) * 100.0f);
            ys[i] = Math.round(clamp(ry, 0f, effHeightMm) * 100.0f);
        }
        int widthMmX10 = Math.round(effWidthMm * 10.0f);
        int heightMmX10 = Math.round(effHeightMm * 10.0f);
        if (isPointerDown) {
            onPtpContactsDown(widthMmX10, heightMmX10, ids, xs, ys, count);
        } else {
            onPtpContactsMove(widthMmX10, heightMmX10, ids, xs, ys, count);
        }
        lastEventTime = event.getEventTime();
    }

    private void dispatchPtpPointerUp(MotionEvent event, float resX, float resY, TouchpadRotation rotationMode) {
        float[] dims = computeSurfaceDims(event, resX, resY, rotationMode);
        float rawMinX = dims[0];
        float rawMinY = dims[1];
        float rawWidthMm = dims[2];
        float rawHeightMm = dims[3];
        float effWidthMm = dims[4];
        float effHeightMm = dims[5];

        int upIndex = event.getActionIndex();
        int upId = event.getPointerId(upIndex);
        int total = event.getPointerCount();
        int count = Math.min(total, MAX_PTP_CONTACTS);
        int[] ids = new int[count];
        int[] xs = new int[count];
        int[] ys = new int[count];
        boolean upIncluded = false;
        int out = 0;
        for (int i = 0; i < total && out < count; i++) {
            int pid = event.getPointerId(i);
            if (pid == upId) {
                upIncluded = true;
            }
            ids[out] = pid;
            float xMm = clamp((event.getX(i) - rawMinX) / resX, 0f, rawWidthMm);
            float yMm = clamp((event.getY(i) - rawMinY) / resY, 0f, rawHeightMm);
            float rx = toRotatedSurfaceMmX(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
            float ry = toRotatedSurfaceMmY(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
            xs[out] = Math.round(clamp(rx, 0f, effWidthMm) * 100.0f);
            ys[out] = Math.round(clamp(ry, 0f, effHeightMm) * 100.0f);
            out++;
        }
        if (!upIncluded && upIndex >= 0 && upIndex < total && count > 0) {
            ids[count - 1] = upId;
            float xMm = clamp((event.getX(upIndex) - rawMinX) / resX, 0f, rawWidthMm);
            float yMm = clamp((event.getY(upIndex) - rawMinY) / resY, 0f, rawHeightMm);
            float rx = toRotatedSurfaceMmX(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
            float ry = toRotatedSurfaceMmY(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
            xs[count - 1] = Math.round(clamp(rx, 0f, effWidthMm) * 100.0f);
            ys[count - 1] = Math.round(clamp(ry, 0f, effHeightMm) * 100.0f);
        }
        int widthMmX10 = Math.round(effWidthMm * 10.0f);
        int heightMmX10 = Math.round(effHeightMm * 10.0f);
        onPtpPointerUp(widthMmX10, heightMmX10, ids, xs, ys, out, upId);
        lastEventTime = event.getEventTime();
    }

    private void dispatchPtpAllUp(MotionEvent event, float resX, float resY, TouchpadRotation rotationMode) {
        float[] dims = computeSurfaceDims(event, resX, resY, rotationMode);
        float rawMinX = dims[0];
        float rawMinY = dims[1];
        float rawWidthMm = dims[2];
        float rawHeightMm = dims[3];
        float effWidthMm = dims[4];
        float effHeightMm = dims[5];

        int lastId = event.getPointerId(0);
        float xMm = clamp((event.getX(0) - rawMinX) / resX, 0f, rawWidthMm);
        float yMm = clamp((event.getY(0) - rawMinY) / resY, 0f, rawHeightMm);
        float rx = toRotatedSurfaceMmX(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
        float ry = toRotatedSurfaceMmY(xMm, yMm, rawWidthMm, rawHeightMm, rotationMode);
        int xHimetric = Math.round(clamp(rx, 0f, effWidthMm) * 100.0f);
        int yHimetric = Math.round(clamp(ry, 0f, effHeightMm) * 100.0f);

        onPtpAllUp(Math.round(effWidthMm * 10.0f), Math.round(effHeightMm * 10.0f), lastId, xHimetric, yHimetric);
        lastEventTime = event.getEventTime();
    }

    void onPtpContactsDown(int widthMmX10, int heightMmX10, int[] pointerIds, int[] xHimetric, int[] yHimetric, int count) {
        if (state != State.NATIVE_PTP_PASSTHROUGH) {
            if (state == State.TAP_DRAG) {
                callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
            }
            if (state == State.TWO_FINGER_PINCH) {
                callbacks.onPinchEnd();
            }
            if (state == State.THREE_FINGER_APP_SWITCH) {
                callbacks.onAppSwitchEnd();
            }
            cancelPendingTapRelease();
            ptpTrackedCount = 0;
            state = State.NATIVE_PTP_PASSTHROUGH;
        }
        if (count > maxPointerCount) {
            maxPointerCount = count;
        }
        emitPtpSnapshot(widthMmX10, heightMmX10, pointerIds, xHimetric, yHimetric, count, -1);
    }

    void onPtpContactsMove(int widthMmX10, int heightMmX10, int[] pointerIds, int[] xHimetric, int[] yHimetric, int count) {
        if (state != State.NATIVE_PTP_PASSTHROUGH) {
            return;
        }
        emitPtpSnapshot(widthMmX10, heightMmX10, pointerIds, xHimetric, yHimetric, count, -1);
    }

    void onPtpPointerUp(int widthMmX10, int heightMmX10, int[] pointerIds, int[] xHimetric, int[] yHimetric, int count, int upPointerId) {
        if (state != State.NATIVE_PTP_PASSTHROUGH) {
            return;
        }
        emitPtpSnapshot(widthMmX10, heightMmX10, pointerIds, xHimetric, yHimetric, count, upPointerId);
    }

    void onPtpAllUp(int widthMmX10, int heightMmX10, int lastPointerId, int xHimetric, int yHimetric) {
        if (state == State.NATIVE_PTP_PASSTHROUGH && ptpTrackedCount > 0) {
            TouchpadBridgeClient.Contact[] out = new TouchpadBridgeClient.Contact[ptpTrackedCount];
            for (int i = 0; i < ptpTrackedCount; i++) {
                int pid = ptpTrackedIds[i];
                int cx = (pid == lastPointerId) ? xHimetric : ptpTrackedLastX[i];
                int cy = (pid == lastPointerId) ? yHimetric : ptpTrackedLastY[i];
                out[i] = new TouchpadBridgeClient.Contact(pid, TouchpadBridgeClient.CONTACT_UP, cx, cy);
            }
            ptpTrackedCount = 0;
            callbacks.onPtpFrame(widthMmX10, heightMmX10, out, out.length);
        } else {
            ptpTrackedCount = 0;
        }
        lastSingleTapUpTime = 0L;
        clearGestureStateToIdle();
    }

    private void emitPtpSnapshot(int widthMmX10, int heightMmX10, int[] pointerIds, int[] xHimetric, int[] yHimetric, int count, int upPointerId) {
        int n = Math.min(count, MAX_PTP_CONTACTS);
        TouchpadBridgeClient.Contact[] out = new TouchpadBridgeClient.Contact[MAX_PTP_CONTACTS];
        int outCount = 0;

        for (int i = 0; i < n && outCount < MAX_PTP_CONTACTS; i++) {
            int pid = pointerIds[i];
            int cx = xHimetric[i];
            int cy = yHimetric[i];
            int trackedIdx = findTrackedPtpIndex(pid);

            if (pid == upPointerId) {
                if (trackedIdx >= 0) {
                    removeTrackedPtpAt(trackedIdx);
                    out[outCount++] = new TouchpadBridgeClient.Contact(pid, TouchpadBridgeClient.CONTACT_UP, cx, cy);
                }
            } else {
                if (trackedIdx < 0) {
                    if (ptpTrackedCount < MAX_PTP_CONTACTS) {
                        ptpTrackedIds[ptpTrackedCount] = pid;
                        ptpTrackedLastX[ptpTrackedCount] = cx;
                        ptpTrackedLastY[ptpTrackedCount] = cy;
                        ptpTrackedCount++;
                        out[outCount++] = new TouchpadBridgeClient.Contact(pid, TouchpadBridgeClient.CONTACT_DOWN, cx, cy);
                    }
                } else {
                    ptpTrackedLastX[trackedIdx] = cx;
                    ptpTrackedLastY[trackedIdx] = cy;
                    out[outCount++] = new TouchpadBridgeClient.Contact(pid, TouchpadBridgeClient.CONTACT_MOVE, cx, cy);
                }
            }
        }

        if (outCount > 0) {
            callbacks.onPtpFrame(widthMmX10, heightMmX10, out, outCount);
        }
    }

    private int findTrackedPtpIndex(int pointerId) {
        for (int i = 0; i < ptpTrackedCount; i++) {
            if (ptpTrackedIds[i] == pointerId) {
                return i;
            }
        }
        return -1;
    }

    private void removeTrackedPtpAt(int index) {
        int last = ptpTrackedCount - 1;
        if (index < last) {
            ptpTrackedIds[index] = ptpTrackedIds[last];
            ptpTrackedLastX[index] = ptpTrackedLastX[last];
            ptpTrackedLastY[index] = ptpTrackedLastY[last];
        }
        ptpTrackedCount--;
    }

    private void clearGestureStateToIdle() {
        state = State.IDLE;
        maxPointerCount = 0;
        physicalButtonPressed = false;
        currentPhysicalButtonDown = false;
        twoFingerDragMoved = false;
        primaryPointerId = -1;
        secondPointerId = -1;
        totalMoveMm = 0f;
        moveAccumX = 0f;
        moveAccumY = 0f;
        scrollAccumV = 0f;
        scrollAccumH = 0f;
        pinchAccum = 0f;
        multiStartX = 0f;
        multiStartY = 0f;
        multiLastX = 0f;
        multiLastY = 0f;
        multiMaxMoveMm = 0f;
        appSwitchAccumX = 0f;
        smoothedSpeedMmPerSec = -1.0f;
    }

    void onPrimaryDown(int pointerId, float xMm, float yMm, long eventTime, boolean hasPhysicalButton) {
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
        }
        if (state == State.THREE_FINGER_APP_SWITCH) {
            callbacks.onAppSwitchEnd();
        }
        if (state == State.NATIVE_PTP_PASSTHROUGH || ptpTrackedCount > 0) {
            ptpTrackedCount = 0;
            callbacks.onPtpReset();
        }
        primaryPointerId = pointerId;
        secondPointerId = -1;
        startX0 = lastX0 = xMm;
        startY0 = lastY0 = yMm;
        totalMoveMm = 0f;
        moveAccumX = 0f;
        moveAccumY = 0f;
        scrollAccumV = 0f;
        scrollAccumH = 0f;
        pinchAccum = 0f;
        multiStartX = multiLastX = 0f;
        multiStartY = multiLastY = 0f;
        multiMaxMoveMm = 0f;
        appSwitchAccumX = 0f;
        maxPointerCount = 1;
        physicalButtonPressed = hasPhysicalButton;
        currentPhysicalButtonDown = hasPhysicalButton;
        twoFingerDragMoved = false;
        gestureStartTime = eventTime;
        lastEventTime = eventTime;
        smoothedSpeedMmPerSec = -1.0f;
        state = State.ONE_FINGER_UNDECIDED;
    }

    void onTwoFingersDown(int id0, float x0Mm, float y0Mm, int id1, float x1Mm, float y1Mm, long eventTime) {
        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
        }
        if (maxPointerCount < 2) {
            maxPointerCount = 2;
        }
        if (state == State.WAIT_ALL_UP ||
                state == State.THREE_FINGER_UNDECIDED ||
                state == State.THREE_FINGER_APP_SWITCH ||
                state == State.FOUR_FINGER_UNDECIDED) {
            // Ignore re-touch after 3+/4+ finger gesture until all fingers lift
            return;
        }

        primaryPointerId = id0;
        secondPointerId = id1;
        startX0 = lastX0 = x0Mm;
        startY0 = lastY0 = y0Mm;
        startX1 = lastX1 = x1Mm;
        startY1 = lastY1 = y1Mm;
        startMidX = lastMidX = (x0Mm + x1Mm) * 0.5f;
        startMidY = lastMidY = (y0Mm + y1Mm) * 0.5f;
        startPinchDist = lastPinchDist = hypot(x1Mm - x0Mm, y1Mm - y0Mm);
        scrollAccumV = 0f;
        scrollAccumH = 0f;
        pinchAccum = 0f;
        twoFingerDragMoved = false;
        lastEventTime = eventTime;
        smoothedSpeedMmPerSec = -1.0f;
        state = State.TWO_FINGER_UNDECIDED;
    }

    void onThreeFingersDown(float midXMm, float midYMm, long eventTime) {
        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
        }
        if (maxPointerCount < 3) {
            maxPointerCount = 3;
        }
        if (!windowsGesturesEnabled ||
                state == State.WAIT_ALL_UP ||
                state == State.FOUR_FINGER_UNDECIDED ||
                state == State.THREE_FINGER_APP_SWITCH) {
            if (!windowsGesturesEnabled) {
                state = State.WAIT_ALL_UP;
            }
            return;
        }

        multiStartX = multiLastX = midXMm;
        multiStartY = multiLastY = midYMm;
        multiMaxMoveMm = 0f;
        appSwitchAccumX = 0f;
        lastEventTime = eventTime;
        state = State.THREE_FINGER_UNDECIDED;
    }

    void onFourFingersDown(float midXMm, float midYMm, long eventTime) {
        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
        }
        if (state == State.THREE_FINGER_APP_SWITCH) {
            callbacks.onAppSwitchEnd();
            maxPointerCount = 4;
            state = State.WAIT_ALL_UP;
            return;
        }
        if (maxPointerCount < 4) {
            maxPointerCount = 4;
        }
        if (!windowsGesturesEnabled || state == State.WAIT_ALL_UP) {
            state = State.WAIT_ALL_UP;
            return;
        }

        multiStartX = multiLastX = midXMm;
        multiStartY = multiLastY = midYMm;
        multiMaxMoveMm = 0f;
        appSwitchAccumX = 0f;
        lastEventTime = eventTime;
        state = State.FOUR_FINGER_UNDECIDED;
    }

    void onFiveOrMoreFingers() {
        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
        }
        if (state == State.THREE_FINGER_APP_SWITCH) {
            callbacks.onAppSwitchEnd();
        }
        maxPointerCount = 5;
        state = State.WAIT_ALL_UP;
    }

    void onMultiFingerMove(int pointerCount, float midXMm, float midYMm, long eventTime) {
        if (state == State.WAIT_ALL_UP || state == State.IDLE) {
            return;
        }

        if (currentPhysicalButtonDown) {
            multiLastX = midXMm;
            multiLastY = midYMm;
            lastEventTime = eventTime;
            return;
        }

        if (state == State.THREE_FINGER_UNDECIDED && pointerCount == 3) {
            float dx = midXMm - multiStartX;
            float dy = midYMm - multiStartY;
            float dist = hypot(dx, dy);
            if (dist > multiMaxMoveMm) {
                multiMaxMoveMm = dist;
            }

            float absX = Math.abs(dx);
            float absY = Math.abs(dy);
            if (absY >= MULTI_FINGER_SWIPE_THRESHOLD_MM && absY >= absX * MULTI_FINGER_SWIPE_AXIS_RATIO) {
                callbacks.onWindowsGesture(dy < 0f ? WindowsGesture.TASK_VIEW : WindowsGesture.SHOW_DESKTOP);
                state = State.WAIT_ALL_UP;
            } else if (absX >= MULTI_FINGER_SWIPE_THRESHOLD_MM && absX >= absY * MULTI_FINGER_SWIPE_AXIS_RATIO) {
                state = State.THREE_FINGER_APP_SWITCH;
                appSwitchAccumX = 0f;
                callbacks.onAppSwitchStep(dx > 0f);
            }
        } else if (state == State.THREE_FINGER_APP_SWITCH && pointerCount == 3) {
            float stepDx = midXMm - multiLastX;
            appSwitchAccumX += stepDx;
            while (appSwitchAccumX >= APP_SWITCH_STEP_MM) {
                appSwitchAccumX -= APP_SWITCH_STEP_MM;
                callbacks.onAppSwitchStep(true);
            }
            while (appSwitchAccumX <= -APP_SWITCH_STEP_MM) {
                appSwitchAccumX += APP_SWITCH_STEP_MM;
                callbacks.onAppSwitchStep(false);
            }
        } else if (state == State.FOUR_FINGER_UNDECIDED && pointerCount == 4) {
            float dx = midXMm - multiStartX;
            float dy = midYMm - multiStartY;
            float dist = hypot(dx, dy);
            if (dist > multiMaxMoveMm) {
                multiMaxMoveMm = dist;
            }

            float absX = Math.abs(dx);
            float absY = Math.abs(dy);
            if (absY >= MULTI_FINGER_SWIPE_THRESHOLD_MM && absY >= absX * MULTI_FINGER_SWIPE_AXIS_RATIO) {
                callbacks.onWindowsGesture(dy < 0f ? WindowsGesture.TASK_VIEW : WindowsGesture.SHOW_DESKTOP);
                state = State.WAIT_ALL_UP;
            } else if (absX >= MULTI_FINGER_SWIPE_THRESHOLD_MM && absX >= absY * MULTI_FINGER_SWIPE_AXIS_RATIO) {
                callbacks.onWindowsGesture(dx < 0f
                        ? WindowsGesture.VIRTUAL_DESKTOP_NEXT
                        : WindowsGesture.VIRTUAL_DESKTOP_PREV);
                state = State.WAIT_ALL_UP;
            }
        }

        multiLastX = midXMm;
        multiLastY = midYMm;
        lastEventTime = eventTime;
    }

    void onSingleFingerMove(int pointerId, float xMm, float yMm, long eventTime) {
        if (state == State.WAIT_ALL_UP ||
                state == State.IDLE ||
                state == State.THREE_FINGER_UNDECIDED ||
                state == State.THREE_FINGER_APP_SWITCH ||
                state == State.FOUR_FINGER_UNDECIDED) {
            return;
        }
        if (state == State.TWO_FINGER_UNDECIDED) {
            // One finger lifted during a potential two-finger tap; track the remaining finger
            // against its own start coordinate without corrupting the other finger's record.
            if (pointerId == primaryPointerId) {
                lastX0 = xMm;
                lastY0 = yMm;
                if (hypot(lastX0 - startX0, lastY0 - startY0) > TWO_FINGER_TAP_MAX_MOVE_MM) {
                    state = State.WAIT_ALL_UP;
                }
            } else if (pointerId == secondPointerId) {
                lastX1 = xMm;
                lastY1 = yMm;
                if (hypot(lastX1 - startX1, lastY1 - startY1) > TWO_FINGER_TAP_MAX_MOVE_MM) {
                    state = State.WAIT_ALL_UP;
                }
            }
            lastEventTime = eventTime;
            return;
        }
        if (pointerId != primaryPointerId) {
            primaryPointerId = pointerId;
            lastX0 = xMm;
            lastY0 = yMm;
            lastEventTime = eventTime;
            return;
        }

        float dxMm = xMm - lastX0;
        float dyMm = yMm - lastY0;
        float stepDistMm = hypot(dxMm, dyMm);
        long dtMs = eventTime - lastEventTime;

        lastX0 = xMm;
        lastY0 = yMm;
        lastEventTime = eventTime;

        if (stepDistMm == 0f) {
            return;
        }

        totalMoveMm += stepDistMm;

        if (state == State.ONE_FINGER_UNDECIDED) {
            float distFromStart = hypot(xMm - startX0, yMm - startY0);
            if (distFromStart >= MOVE_THRESHOLD_MM || totalMoveMm >= TAP_MAX_MOVE_MM) {
                if (!physicalButtonPressed &&
                        lastSingleTapUpTime > 0 &&
                        (gestureStartTime - lastSingleTapUpTime) <= DOUBLE_TAP_WINDOW_MS) {
                    // Double-tap-and-drag
                    cancelPendingTapRelease();
                    callbacks.onMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                    state = State.TAP_DRAG;
                } else {
                    state = State.ONE_FINGER_MOVE;
                }
            }
        }

        if (state == State.ONE_FINGER_MOVE || state == State.TAP_DRAG) {
            emitPointerMove(dxMm, dyMm, dtMs);
        }
    }

    void onTwoFingerMove(float x0Mm, float y0Mm, float x1Mm, float y1Mm, long eventTime) {
        if (state == State.WAIT_ALL_UP ||
                state == State.IDLE ||
                state == State.THREE_FINGER_UNDECIDED ||
                state == State.THREE_FINGER_APP_SWITCH ||
                state == State.FOUR_FINGER_UNDECIDED) {
            return;
        }

        float midX = (x0Mm + x1Mm) * 0.5f;
        float midY = (y0Mm + y1Mm) * 0.5f;
        float curDist = hypot(x1Mm - x0Mm, y1Mm - y0Mm);

        // Support physical clickpad click-and-drag with two fingers (e.g. thumb holds physical
        // click button while index finger drags): do not enter scroll/pinch while a physical
        // button is held down.
        if (currentPhysicalButtonDown && state == State.TWO_FINGER_UNDECIDED) {
            float dx0 = x0Mm - lastX0;
            float dy0 = y0Mm - lastY0;
            float dx1 = x1Mm - lastX1;
            float dy1 = y1Mm - lastY1;
            float move0 = hypot(x0Mm - startX0, y0Mm - startY0);
            float move1 = hypot(x1Mm - startX1, y1Mm - startY1);
            if (!twoFingerDragMoved && (move0 >= MOVE_THRESHOLD_MM || move1 >= MOVE_THRESHOLD_MM)) {
                twoFingerDragMoved = true;
            }
            if (twoFingerDragMoved) {
                long dtMs = eventTime - lastEventTime;
                if (hypot(dx0, dy0) >= hypot(dx1, dy1)) {
                    emitPointerMove(dx0, dy0, dtMs);
                } else {
                    emitPointerMove(dx1, dy1, dtMs);
                }
            }
            lastX0 = x0Mm;
            lastY0 = y0Mm;
            lastX1 = x1Mm;
            lastY1 = y1Mm;
            lastMidX = midX;
            lastMidY = midY;
            lastPinchDist = curDist;
            lastEventTime = eventTime;
            return;
        }

        if (state == State.TWO_FINGER_UNDECIDED) {
            float v0x = x0Mm - startX0;
            float v0y = y0Mm - startY0;
            float v1x = x1Mm - startX1;
            float v1y = y1Mm - startY1;
            float panDist = hypot(midX - startMidX, midY - startMidY);
            float pinchDelta = Math.abs(curDist - startPinchDist);
            float dot = v0x * v1x + v0y * v1y;

            if (pinchZoomEnabled &&
                    startPinchDist >= PINCH_MIN_INITIAL_DIST_MM &&
                    pinchDelta >= PINCH_START_DELTA_MM &&
                    (dot <= 0f || pinchDelta >= panDist * 0.95f)) {
                state = State.TWO_FINGER_PINCH;
                // Anchor to current distance so crossing the classification threshold doesn't cause an initial jump
                lastPinchDist = curDist;
                pinchAccum = 0f;
            } else if (panDist >= SCROLL_START_PAN_MM &&
                    (dot > 0f && panDist > pinchDelta * 1.25f)) {
                state = State.TWO_FINGER_SCROLL;
                lastMidX = startMidX;
                lastMidY = startMidY;
                scrollAccumV = 0f;
                scrollAccumH = 0f;
            }
        }

        if (state == State.TWO_FINGER_PINCH) {
            if (curDist >= PINCH_MIN_ACTIVE_DIST_MM && lastPinchDist >= PINCH_MIN_ACTIVE_DIST_MM) {
                double logRatio = Math.log(curDist / lastPinchDist);
                pinchAccum += (float) (logRatio * PINCH_ZOOM_SENSITIVITY);
                short wheelDelta = TouchpadRotationHelper.clampToShort(pinchAccum);
                if (wheelDelta != 0) {
                    pinchAccum -= wheelDelta;
                    callbacks.onPinchZoom(wheelDelta);
                }
            }
            lastPinchDist = curDist;
        } else if (state == State.TWO_FINGER_SCROLL) {
            float panDx = midX - lastMidX;
            float panDy = midY - lastMidY;

            // Light axis dominance filtering to keep vertical scrolls clean without horizontal drift
            float absDx = Math.abs(panDx);
            float absDy = Math.abs(panDy);
            if (absDy > absDx * SCROLL_AXIS_DOMINANCE_RATIO) {
                panDx = 0f;
            } else if (absDx > absDy * SCROLL_AXIS_DOMINANCE_RATIO) {
                panDy = 0f;
            }

            // Natural scrolling matching Windows host:
            // fingers down (+panDy) -> positive WHEEL (scroll up / content moves down)
            // fingers right (+panDx) -> negative HWHEEL (scroll left / content moves right)
            scrollAccumV += panDy * SCROLL_GAIN_UNITS_PER_MM;
            scrollAccumH += -panDx * SCROLL_GAIN_UNITS_PER_MM;

            short vDelta = (short) scrollAccumV;
            short hDelta = (short) scrollAccumH;
            scrollAccumV -= vDelta;
            scrollAccumH -= hDelta;

            if (vDelta != 0 || hDelta != 0) {
                callbacks.onScroll(vDelta, hDelta);
            }
        }

        lastX0 = x0Mm;
        lastY0 = y0Mm;
        lastX1 = x1Mm;
        lastY1 = y1Mm;
        lastMidX = midX;
        lastMidY = midY;
        lastEventTime = eventTime;
    }

    void onPointerUp(int remainingPointers, long eventTime) {
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
            state = State.WAIT_ALL_UP;
        } else if (state == State.THREE_FINGER_APP_SWITCH && remainingPointers < 3) {
            callbacks.onAppSwitchEnd();
            state = State.WAIT_ALL_UP;
        } else if (state == State.TWO_FINGER_SCROLL) {
            // Suppress cursor drift from the trailing finger lifting after a two-finger scroll
            state = State.WAIT_ALL_UP;
        } else if (state == State.TWO_FINGER_UNDECIDED && remainingPointers == 1) {
            if (twoFingerDragMoved) {
                state = currentPhysicalButtonDown ? State.ONE_FINGER_MOVE : State.WAIT_ALL_UP;
            } else {
                // Check if both fingers stayed within tap bounds for two-finger tap right-click
                float move0 = hypot(lastX0 - startX0, lastY0 - startY0);
                float move1 = hypot(lastX1 - startX1, lastY1 - startY1);
                if (move0 > TWO_FINGER_TAP_MAX_MOVE_MM || move1 > TWO_FINGER_TAP_MAX_MOVE_MM) {
                    state = State.WAIT_ALL_UP;
                }
                // Otherwise keep TWO_FINGER_UNDECIDED until the second finger lifts in onAllPointersUp
            }
        }
        lastEventTime = eventTime;
    }

    void onAllPointersUp(long eventTime) {
        long duration = eventTime - gestureStartTime;

        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
            lastSingleTapUpTime = 0L;
        } else if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
            lastSingleTapUpTime = 0L;
        } else if (state == State.THREE_FINGER_APP_SWITCH) {
            callbacks.onAppSwitchEnd();
            lastSingleTapUpTime = 0L;
        } else if (state == State.THREE_FINGER_UNDECIDED &&
                maxPointerCount == 3 &&
                !physicalButtonPressed &&
                duration <= MULTI_FINGER_TAP_MAX_DURATION_MS &&
                multiMaxMoveMm <= MULTI_FINGER_TAP_MAX_MOVE_MM) {
            callbacks.onWindowsGesture(WindowsGesture.SEARCH);
            lastSingleTapUpTime = 0L;
        } else if (state == State.FOUR_FINGER_UNDECIDED &&
                maxPointerCount == 4 &&
                !physicalButtonPressed &&
                duration <= MULTI_FINGER_TAP_MAX_DURATION_MS &&
                multiMaxMoveMm <= MULTI_FINGER_TAP_MAX_MOVE_MM) {
            callbacks.onWindowsGesture(WindowsGesture.NOTIFICATION_CENTER);
            lastSingleTapUpTime = 0L;
        } else if (state == State.ONE_FINGER_UNDECIDED &&
                maxPointerCount == 1 &&
                !physicalButtonPressed &&
                totalMoveMm <= TAP_MAX_MOVE_MM &&
                duration <= SINGLE_TAP_MAX_DURATION_MS) {
            triggerTapClick(MouseButtonPacket.BUTTON_LEFT);
            lastSingleTapUpTime = eventTime;
        } else if (state == State.TWO_FINGER_UNDECIDED &&
                maxPointerCount == 2 &&
                !physicalButtonPressed &&
                duration <= TWO_FINGER_TAP_MAX_DURATION_MS) {
            float move0 = hypot(lastX0 - startX0, lastY0 - startY0);
            float move1 = hypot(lastX1 - startX1, lastY1 - startY1);
            if (move0 <= TWO_FINGER_TAP_MAX_MOVE_MM && move1 <= TWO_FINGER_TAP_MAX_MOVE_MM) {
                triggerTapClick(MouseButtonPacket.BUTTON_RIGHT);
            }
            lastSingleTapUpTime = 0L;
        } else if (state != State.ONE_FINGER_UNDECIDED) {
            lastSingleTapUpTime = 0L;
        }

        clearGestureStateToIdle();
    }

    private void emitPointerMove(float dxMm, float dyMm, long dtMs) {
        float dtSec = dtMs / 1000.0f;
        if (dtSec < MIN_DT_SEC) {
            dtSec = MIN_DT_SEC;
        } else if (dtSec > MAX_DT_SEC) {
            dtSec = MAX_DT_SEC;
        }

        float instantSpeed = hypot(dxMm, dyMm) / dtSec;
        if (smoothedSpeedMmPerSec < 0f || dtMs > SPEED_RESET_GAP_MS) {
            smoothedSpeedMmPerSec = instantSpeed;
        } else {
            smoothedSpeedMmPerSec += SPEED_EMA_ALPHA * (instantSpeed - smoothedSpeedMmPerSec);
        }

        float gain = computePointerGain(smoothedSpeedMmPerSec, pointerSpeedScale, accelerationMode);

        moveAccumX += dxMm * gain;
        moveAccumY += dyMm * gain;

        short deltaX = TouchpadRotationHelper.clampToShort(moveAccumX);
        short deltaY = TouchpadRotationHelper.clampToShort(moveAccumY);
        moveAccumX -= deltaX;
        moveAccumY -= deltaY;

        if (deltaX != 0 || deltaY != 0) {
            callbacks.onPointerMove(deltaX, deltaY);
        }
    }

    private static float smoothstep(float t) {
        return t * t * (3.0f - 2.0f * t);
    }

    static float computePointerGain(float speedMmPerSec, float speedScale, TouchpadAcceleration accelMode) {
        float medMult;
        float fastMult;
        if (accelMode == TouchpadAcceleration.OFF) {
            return BASE_GAIN_SLOW * speedScale;
        } else if (accelMode == TouchpadAcceleration.MEDIUM) {
            medMult = 2.1f;
            fastMult = 3.4f;
        } else if (accelMode == TouchpadAcceleration.HIGH) {
            medMult = 2.8f;
            fastMult = 4.6f;
        } else {
            // LOW (Recommended default): gentle acceleration for precise slow movement & smooth fast flicks
            medMult = 1.6f;
            fastMult = 2.4f;
        }

        float accelMultiplier;
        if (speedMmPerSec <= SLOW_SPEED_MM_S) {
            accelMultiplier = 1.0f;
        } else if (speedMmPerSec <= MED_SPEED_MM_S) {
            float t = smoothstep((speedMmPerSec - SLOW_SPEED_MM_S) / (MED_SPEED_MM_S - SLOW_SPEED_MM_S));
            accelMultiplier = 1.0f + t * (medMult - 1.0f);
        } else if (speedMmPerSec <= FAST_SPEED_MM_S) {
            float t = smoothstep((speedMmPerSec - MED_SPEED_MM_S) / (FAST_SPEED_MM_S - MED_SPEED_MM_S));
            accelMultiplier = medMult + t * (fastMult - medMult);
        } else {
            accelMultiplier = fastMult;
        }

        return BASE_GAIN_SLOW * accelMultiplier * speedScale;
    }

    private void triggerTapClick(byte button) {
        if (button == MouseButtonPacket.BUTTON_LEFT) {
            if (handler != null) {
                handler.removeCallbacks(releaseLeftTapRunnable);
            }
            if (syntheticLeftTapDown) {
                callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
            }
            syntheticLeftTapDown = true;
            callbacks.onMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
            if (handler != null) {
                handler.postDelayed(releaseLeftTapRunnable, TAP_CLICK_RELEASE_DELAY_MS);
            } else {
                syntheticLeftTapDown = false;
                callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
            }
        } else if (button == MouseButtonPacket.BUTTON_RIGHT) {
            if (handler != null) {
                handler.removeCallbacks(releaseRightTapRunnable);
            }
            if (syntheticRightTapDown) {
                callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
            }
            syntheticRightTapDown = true;
            callbacks.onMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
            if (handler != null) {
                handler.postDelayed(releaseRightTapRunnable, TAP_CLICK_RELEASE_DELAY_MS);
            } else {
                syntheticRightTapDown = false;
                callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
            }
        }
    }

    private void cancelPendingTapRelease() {
        if (handler != null) {
            handler.removeCallbacks(releaseLeftTapRunnable);
            handler.removeCallbacks(releaseRightTapRunnable);
        }
        if (syntheticLeftTapDown) {
            syntheticLeftTapDown = false;
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (syntheticRightTapDown) {
            syntheticRightTapDown = false;
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
        }
    }

    private static float getAxisResolution(MotionEvent event, int axis) {
        InputDevice device = event.getDevice();
        if (device != null) {
            InputDevice.MotionRange range = device.getMotionRange(axis, event.getSource());
            if (range != null) {
                if (range.getResolution() > 0f) {
                    return range.getResolution();
                }
                if (range.getRange() > 0f) {
                    return range.getRange() / DEFAULT_TOUCHPAD_WIDTH_MM;
                }
            }
        }
        return 15.0f;
    }

    private static float[] computeSurfaceDims(MotionEvent event, float resX, float resY, TouchpadRotation mode) {
        float rawMinX = 0f;
        float rawMinY = 0f;
        float rawWidthMm = DEFAULT_TOUCHPAD_FALLBACK_SURFACE_MM;
        float rawHeightMm = DEFAULT_TOUCHPAD_FALLBACK_SURFACE_MM;

        InputDevice device = event.getDevice();
        if (device != null) {
            int source = event.getSource();
            InputDevice.MotionRange xRange = device.getMotionRange(MotionEvent.AXIS_X, source);
            InputDevice.MotionRange yRange = device.getMotionRange(MotionEvent.AXIS_Y, source);
            if (xRange != null && xRange.getRange() > 0f) {
                rawMinX = xRange.getMin();
                rawWidthMm = xRange.getRange() / resX;
            }
            if (yRange != null && yRange.getRange() > 0f) {
                rawMinY = yRange.getMin();
                rawHeightMm = yRange.getRange() / resY;
            }
        }

        boolean swap = TouchpadRotationHelper.swapsDimensions(mode);
        float effWidthMm = swap ? rawHeightMm : rawWidthMm;
        float effHeightMm = swap ? rawWidthMm : rawHeightMm;
        return new float[] { rawMinX, rawMinY, rawWidthMm, rawHeightMm, effWidthMm, effHeightMm };
    }

    static float toRotatedSurfaceMmX(float xMm, float yMm, float rawWidthMm, float rawHeightMm, TouchpadRotation mode) {
        if (mode == null) {
            return xMm;
        }
        switch (mode) {
            case ROTATE_90:
                return rawHeightMm - yMm;
            case ROTATE_180:
                return rawWidthMm - xMm;
            case ROTATE_270:
            case SWAP_XY:
                return yMm;
            case OFF:
            case AUTO:
            default:
                return xMm;
        }
    }

    static float toRotatedSurfaceMmY(float xMm, float yMm, float rawWidthMm, float rawHeightMm, TouchpadRotation mode) {
        if (mode == null) {
            return yMm;
        }
        switch (mode) {
            case ROTATE_90:
            case SWAP_XY:
                return xMm;
            case ROTATE_180:
                return rawHeightMm - yMm;
            case ROTATE_270:
                return rawWidthMm - xMm;
            case OFF:
            case AUTO:
            default:
                return yMm;
        }
    }

    private static float clamp(float val, float min, float max) {
        if (val < min) return min;
        if (val > max) return max;
        return val;
    }

    private static float toRotatedMmX(float rawX, float rawY, float resX, float resY, TouchpadRotation mode) {
        return TouchpadRotationHelper.transformRelativeX(rawX / resX, rawY / resY, mode);
    }

    private static float toRotatedMmY(float rawX, float rawY, float resX, float resY, TouchpadRotation mode) {
        return TouchpadRotationHelper.transformRelativeY(rawX / resX, rawY / resY, mode);
    }

    private static float computeCentroidMmX(MotionEvent event, int count, float resX, float resY, TouchpadRotation mode) {
        float sum = 0f;
        for (int i = 0; i < count; i++) {
            sum += toRotatedMmX(event.getX(i), event.getY(i), resX, resY, mode);
        }
        return sum / count;
    }

    private static float computeCentroidMmY(MotionEvent event, int count, float resX, float resY, TouchpadRotation mode) {
        float sum = 0f;
        for (int i = 0; i < count; i++) {
            sum += toRotatedMmY(event.getX(i), event.getY(i), resX, resY, mode);
        }
        return sum / count;
    }

    private static float hypot(float dx, float dy) {
        return (float) Math.sqrt(dx * dx + dy * dy);
    }
}
