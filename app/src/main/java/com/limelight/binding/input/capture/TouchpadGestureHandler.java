package com.limelight.binding.input.capture;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.MotionEvent;

import com.limelight.binding.input.TouchpadRotation;
import com.limelight.nvstream.input.MouseButtonPacket;

/**
 * Multi-touch gesture recognizer for captured raw physical touchpads (SOURCE_TOUCHPAD under
 * Android 17+ POINTER_CAPTURE_MODE_ABSOLUTE) plus Android 14+ system-classified pinch fallback.
 *
 * Supports:
 * - Single-finger pointer movement with velocity-based acceleration, sub-pixel accumulation,
 *   and external touchpad X/Y sensitivity scaling
 * - Single-finger tap-to-click and double-tap-and-drag
 * - Two-finger tap for right-click
 * - Two-finger parallel natural scrolling (vertical and horizontal) with scroll-speed scaling
 * - Two-finger pinch/spread zoom mapped to Ctrl + Mouse Wheel on the host PC
 * - Physical clickpad press-and-drag without spurious tap clicks
 */
public class TouchpadGestureHandler {
    public interface Callbacks {
        void onPointerMove(short deltaX, short deltaY);
        void onMouseButtonDown(byte button);
        void onMouseButtonUp(byte button);
        void onScroll(short vScrollDelta, short hScrollDelta);
        void onPinchZoom(short wheelDelta);
        void onPinchEnd();
    }

    enum State {
        IDLE,
        ONE_FINGER_UNDECIDED,
        ONE_FINGER_MOVE,
        TAP_DRAG,
        TWO_FINGER_UNDECIDED,
        TWO_FINGER_SCROLL,
        TWO_FINGER_PINCH,
        WAIT_ALL_UP
    }

    // Physical millimeter thresholds (device-independent across touchpad sizes)
    private static final float DEFAULT_TOUCHPAD_WIDTH_MM = 90.0f;
    private static final float MOVE_THRESHOLD_MM = 1.4f;
    private static final float TAP_MAX_MOVE_MM = 2.5f;
    private static final long SINGLE_TAP_MAX_DURATION_MS = 220L;
    private static final long DOUBLE_TAP_WINDOW_MS = 240L;
    private static final long TWO_FINGER_TAP_MAX_DURATION_MS = 260L;
    private static final float TWO_FINGER_TAP_MAX_MOVE_MM = 3.5f;
    private static final long TAP_CLICK_RELEASE_DELAY_MS = 50L;

    // Two-finger gesture classification thresholds
    private static final float SCROLL_START_PAN_MM = 2.0f;
    private static final float PINCH_START_DELTA_MM = 3.0f;
    private static final float PINCH_MIN_INITIAL_DIST_MM = 4.0f;
    private static final float PINCH_MIN_ACTIVE_DIST_MM = 3.0f;

    // Pointer acceleration curve (pixels per mm of finger travel)
    private static final float MIN_DT_SEC = 0.004f;
    private static final float MAX_DT_SEC = 0.050f;
    private static final float SLOW_SPEED_MM_S = 15.0f;
    private static final float MED_SPEED_MM_S = 110.0f;
    private static final float FAST_SPEED_MM_S = 300.0f;
    private static final float GAIN_SLOW = 15.0f;
    private static final float GAIN_MED = 32.0f;
    private static final float GAIN_FAST = 48.0f;

    // Scroll & Pinch tuning (high-res wheel units, 120 = 1 standard mouse wheel detent)
    private static final float SCROLL_GAIN_UNITS_PER_MM = 24.0f;
    private static final float SCROLL_AXIS_DOMINANCE_RATIO = 2.5f;
    private static final float PINCH_ZOOM_SENSITIVITY = 950.0f;
    private static final int PINCH_WHEEL_STEP = 120;

    private final Callbacks callbacks;
    private final Handler handler;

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

    // User-configurable sensitivity scales (default 1.0f)
    private float pointerScaleX = 1.0f;
    private float pointerScaleY = 1.0f;
    private float scrollScale = 1.0f;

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

    // Package-private constructor for unit tests without Android Looper
    TouchpadGestureHandler(Callbacks callbacks, Handler handler) {
        this.callbacks = callbacks;
        this.handler = handler;
    }

    public State getState() {
        return state;
    }

    public void setSensitivityScales(float scaleX, float scaleY, float scrollScale) {
        this.pointerScaleX = Math.max(0.1f, scaleX);
        this.pointerScaleY = Math.max(0.1f, scaleY);
        this.scrollScale = Math.max(0.2f, scrollScale);
    }

    public void reset() {
        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (state == State.TWO_FINGER_PINCH || systemPinchActive) {
            callbacks.onPinchEnd();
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
        systemPinchAccum = 0f;
        systemPinchActive = false;
    }

    /**
     * Fallback handler for Android 14+ system-classified touchpad pinch events
     * (e.g. uncaptured touchpads in DeX, ChromeOS, or local cursor mode).
     */
    public boolean handleSystemPinchEvent(MotionEvent event) {
        if (event == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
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
            int steps = (int) (systemPinchAccum / PINCH_WHEEL_STEP);
            if (steps != 0) {
                systemPinchAccum -= steps * PINCH_WHEEL_STEP;
                short wheelDelta = TouchpadRotationHelper.clampToShort(steps * PINCH_WHEEL_STEP);
                callbacks.onPinchZoom(wheelDelta);
            }
        }
        return true;
    }

    public boolean handleMotionEvent(
            MotionEvent event,
            int rotation,
            int normalizedButtonState,
            float scaleX,
            float scaleY,
            float scrollScale) {
        if (event == null || event.getPointerCount() == 0) {
            return false;
        }

        setSensitivityScales(scaleX, scaleY, scrollScale);

        int effectiveButtonState = normalizedButtonState | event.getButtonState();
        boolean hasPhysicalButton = (effectiveButtonState & (MotionEvent.BUTTON_PRIMARY |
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
                float x0 = toRotatedMmX(event.getX(0), event.getY(0), resX, resY, rotation);
                float y0 = toRotatedMmY(event.getX(0), event.getY(0), resX, resY, rotation);
                onPrimaryDown(id0, x0, y0, event.getEventTime(), hasPhysicalButton);
                return true;
            }

            case MotionEvent.ACTION_POINTER_DOWN: {
                int pointerCount = event.getPointerCount();
                if (pointerCount == 2) {
                    int id0 = event.getPointerId(0);
                    int id1 = event.getPointerId(1);
                    float x0 = toRotatedMmX(event.getX(0), event.getY(0), resX, resY, rotation);
                    float y0 = toRotatedMmY(event.getX(0), event.getY(0), resX, resY, rotation);
                    float x1 = toRotatedMmX(event.getX(1), event.getY(1), resX, resY, rotation);
                    float y1 = toRotatedMmY(event.getX(1), event.getY(1), resX, resY, rotation);
                    onTwoFingersDown(id0, x0, y0, id1, x1, y1, event.getEventTime());
                } else if (pointerCount >= 3) {
                    onThreeOrMoreFingers();
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                int historySize = event.getHistorySize();
                int pointerCount = event.getPointerCount();
                if (pointerCount == 1) {
                    int id0 = event.getPointerId(0);
                    for (int h = 0; h < historySize; h++) {
                        float hx = toRotatedMmX(event.getHistoricalX(0, h), event.getHistoricalY(0, h), resX, resY, rotation);
                        float hy = toRotatedMmY(event.getHistoricalX(0, h), event.getHistoricalY(0, h), resX, resY, rotation);
                        onSingleFingerMove(id0, hx, hy, event.getHistoricalEventTime(h));
                    }
                    float x0 = toRotatedMmX(event.getX(0), event.getY(0), resX, resY, rotation);
                    float y0 = toRotatedMmY(event.getX(0), event.getY(0), resX, resY, rotation);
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
                        float hx0 = toRotatedMmX(event.getHistoricalX(idx0, h), event.getHistoricalY(idx0, h), resX, resY, rotation);
                        float hy0 = toRotatedMmY(event.getHistoricalX(idx0, h), event.getHistoricalY(idx0, h), resX, resY, rotation);
                        float hx1 = toRotatedMmX(event.getHistoricalX(idx1, h), event.getHistoricalY(idx1, h), resX, resY, rotation);
                        float hy1 = toRotatedMmY(event.getHistoricalX(idx1, h), event.getHistoricalY(idx1, h), resX, resY, rotation);
                        onTwoFingerMove(hx0, hy0, hx1, hy1, event.getHistoricalEventTime(h));
                    }
                    float x0 = toRotatedMmX(event.getX(idx0), event.getY(idx0), resX, resY, rotation);
                    float y0 = toRotatedMmY(event.getX(idx0), event.getY(idx0), resX, resY, rotation);
                    float x1 = toRotatedMmX(event.getX(idx1), event.getY(idx1), resX, resY, rotation);
                    float y1 = toRotatedMmY(event.getX(idx1), event.getY(idx1), resX, resY, rotation);
                    onTwoFingerMove(x0, y0, x1, y1, event.getEventTime());
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                int remainingCount = event.getPointerCount() - 1;
                onPointerUp(remainingCount, event.getEventTime());
                return true;
            }

            case MotionEvent.ACTION_UP: {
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

    void onPrimaryDown(int pointerId, float xMm, float yMm, long eventTime, boolean hasPhysicalButton) {
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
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
        maxPointerCount = 1;
        physicalButtonPressed = hasPhysicalButton;
        currentPhysicalButtonDown = hasPhysicalButton;
        twoFingerDragMoved = false;
        gestureStartTime = eventTime;
        lastEventTime = eventTime;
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
        if (state == State.WAIT_ALL_UP) {
            // Ignore re-touch after 3+ finger cancel until all fingers lift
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
        state = State.TWO_FINGER_UNDECIDED;
    }

    void onThreeOrMoreFingers() {
        if (state == State.TAP_DRAG) {
            callbacks.onMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        }
        if (state == State.TWO_FINGER_PINCH) {
            callbacks.onPinchEnd();
        }
        maxPointerCount = 3;
        state = State.WAIT_ALL_UP;
    }

    void onSingleFingerMove(int pointerId, float xMm, float yMm, long eventTime) {
        if (state == State.WAIT_ALL_UP || state == State.IDLE) {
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
        if (state == State.WAIT_ALL_UP || state == State.IDLE) {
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

            if (startPinchDist >= PINCH_MIN_INITIAL_DIST_MM &&
                    pinchDelta >= PINCH_START_DELTA_MM &&
                    (dot <= 0f || pinchDelta >= panDist * 0.95f)) {
                state = State.TWO_FINGER_PINCH;
                // Keep lastPinchDist at startPinchDist so the initial pinch motion contributes immediately
                lastPinchDist = startPinchDist;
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
                int steps = (int) (pinchAccum / PINCH_WHEEL_STEP);
                if (steps != 0) {
                    pinchAccum -= steps * PINCH_WHEEL_STEP;
                    short wheelDelta = TouchpadRotationHelper.clampToShort(steps * PINCH_WHEEL_STEP);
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
            float scrollGain = SCROLL_GAIN_UNITS_PER_MM * scrollScale;
            scrollAccumV += panDy * scrollGain;
            scrollAccumH += -panDx * scrollGain;

            short vDelta = TouchpadRotationHelper.clampToShort(scrollAccumV);
            short hDelta = TouchpadRotationHelper.clampToShort(scrollAccumH);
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
    }

    private void emitPointerMove(float dxMm, float dyMm, long dtMs) {
        float dtSec = dtMs / 1000.0f;
        if (dtSec < MIN_DT_SEC) {
            dtSec = MIN_DT_SEC;
        } else if (dtSec > MAX_DT_SEC) {
            dtSec = MAX_DT_SEC;
        }

        float speed = hypot(dxMm, dyMm) / dtSec;
        float gain = computePointerGain(speed);

        moveAccumX += dxMm * gain * pointerScaleX;
        moveAccumY += dyMm * gain * pointerScaleY;

        short deltaX = TouchpadRotationHelper.clampToShort(moveAccumX);
        short deltaY = TouchpadRotationHelper.clampToShort(moveAccumY);
        moveAccumX -= deltaX;
        moveAccumY -= deltaY;

        if (deltaX != 0 || deltaY != 0) {
            callbacks.onPointerMove(deltaX, deltaY);
        }
    }

    private static float computePointerGain(float speedMmPerSec) {
        if (speedMmPerSec <= SLOW_SPEED_MM_S) {
            return GAIN_SLOW;
        } else if (speedMmPerSec <= MED_SPEED_MM_S) {
            float t = (speedMmPerSec - SLOW_SPEED_MM_S) / (MED_SPEED_MM_S - SLOW_SPEED_MM_S);
            return GAIN_SLOW + t * (GAIN_MED - GAIN_SLOW);
        } else if (speedMmPerSec <= FAST_SPEED_MM_S) {
            float t = (speedMmPerSec - MED_SPEED_MM_S) / (FAST_SPEED_MM_S - MED_SPEED_MM_S);
            return GAIN_MED + t * (GAIN_FAST - GAIN_MED);
        } else {
            return GAIN_FAST;
        }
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

    private static float toRotatedMmX(float rawX, float rawY, float resX, float resY, int rotation) {
        return TouchpadRotation.x(rawX / resX, rawY / resY, rotation);
    }

    private static float toRotatedMmY(float rawX, float rawY, float resX, float resY, int rotation) {
        return TouchpadRotation.y(rawX / resX, rawY / resY, rotation);
    }

    private static float hypot(float dx, float dy) {
        return (float) Math.sqrt(dx * dx + dy * dy);
    }
}
