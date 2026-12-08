package com.limelight.binding.input.touch;

import android.os.Build;
import android.util.SparseBooleanArray;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;

import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.jni.MoonBridge;

/**
 * Handles native multi-touch screen input passthrough to Sunshine hosts via LiSendTouchEvent().
 *
 * Key responsibilities:
 * - Tracks all active touch pointer IDs to prevent ghost/stuck touches on Android system gestures,
 *   window focus loss, lifecycle transitions, or dropped pointer events.
 * - Normalizes touch coordinates, pressure/hover distance, contact area ellipse, and orientation
 *   into the ranges required by Limelight.h.
 * - Filters out non-finger pointers (stylus/eraser/mouse) when mixed with finger touches.
 * - Gracefully detects LI_ERR_UNSUPPORTED so callers can fall back to AbsoluteTouchContext.
 */
public class NativeTouchHandler {
    public interface TouchEventSender {
        int sendTouchEvent(byte eventType, int pointerId, float x, float y,
                           float pressureOrDistance, float contactAreaMajor,
                           float contactAreaMinor, short rotation);
    }

    public interface HostUnsupportedListener {
        void onHostUnsupported();
    }

    /**
     * Reusable per-pointer sample to keep event dispatch allocation-free and unit-testable.
     */
    public static final class PointerSample {
        public int pointerId;
        public int toolType;
        public float rawX;
        public float rawY;
        public float pressureOrDistance;
        public float contactMajorPx;
        public float contactMinorPx;
        public float orientationRadians;
        public boolean hasOrientationRange;
    }

    private final TouchEventSender sender;
    private final HostUnsupportedListener unsupportedListener;

    // Tracks pointer IDs currently pressed on the host (DOWN sent, UP/CANCEL not yet sent).
    private final SparseBooleanArray activePointers = new SparseBooleanArray();
    private final SparseBooleanArray seenPointers = new SparseBooleanArray();

    // Reusable scratch buffers to avoid per-frame allocations on 120Hz/240Hz touchscreens.
    private final float[] tempContactArea = new float[2];
    private final PointerSample tempSample = new PointerSample();
    private PointerSample[] moveSamples = new PointerSample[10];

    private boolean hostUnsupported = false;

    public NativeTouchHandler(final NvConnection conn, HostUnsupportedListener unsupportedListener) {
        this(new TouchEventSender() {
            @Override
            public int sendTouchEvent(byte eventType, int pointerId, float x, float y,
                                      float pressureOrDistance, float contactAreaMajor,
                                      float contactAreaMinor, short rotation) {
                return conn.sendTouchEvent(eventType, pointerId, x, y,
                        pressureOrDistance, contactAreaMajor, contactAreaMinor, rotation);
            }
        }, unsupportedListener);
    }

    public NativeTouchHandler(TouchEventSender sender, HostUnsupportedListener unsupportedListener) {
        this.sender = sender;
        this.unsupportedListener = unsupportedListener;
        for (int i = 0; i < moveSamples.length; i++) {
            moveSamples[i] = new PointerSample();
        }
    }

    public boolean isHostUnsupported() {
        return hostUnsupported;
    }

    public boolean hasActiveTouches() {
        return activePointers.size() > 0;
    }

    public int getActiveTouchCount() {
        return activePointers.size();
    }

    /**
     * Cancels all currently active touches on the host (e.g. on focus loss, pause, or system gesture).
     */
    public void cancelAllTouches() {
        if (activePointers.size() == 0) {
            return;
        }

        activePointers.clear();
        if (!hostUnsupported) {
            int ret = sender.sendTouchEvent(
                    MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL, 0,
                    0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
                    MoonBridge.LI_ROT_UNKNOWN);
            if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
                markHostUnsupported();
            }
        }
    }

    /**
     * Processes an Android MotionEvent for native multi-touch passthrough.
     *
     * @return true if the event was handled by native multi-touch; false if the host does not
     *         support native touch or the event does not contain applicable finger touch data.
     */
    public boolean handleMotionEvent(View view, View streamView, MotionEvent event) {
        if (hostUnsupported || view == null || streamView == null || event == null) {
            return false;
        }

        int streamWidth = streamView.getWidth();
        int streamHeight = streamView.getHeight();
        if (streamWidth <= 0 || streamHeight <= 0) {
            return false;
        }

        float xOffset = 0.0f;
        float yOffset = 0.0f;
        if (view != streamView) {
            xOffset = view.getX() - streamView.getX();
            yOffset = view.getY() - streamView.getY();
        }

        int actionMasked = event.getActionMasked();
        boolean isCanceledFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (event.getFlags() & MotionEvent.FLAG_CANCELED) != 0;

        if (actionMasked == MotionEvent.ACTION_CANCEL) {
            return handleCancelAll();
        }

        if (actionMasked == MotionEvent.ACTION_MOVE) {
            int pointerCount = event.getPointerCount();
            ensureMoveSampleCapacity(pointerCount);
            for (int i = 0; i < pointerCount; i++) {
                populateSampleFromEvent(event, i, false, moveSamples[i]);
            }
            return handleMove(moveSamples, pointerCount, xOffset, yOffset, streamWidth, streamHeight);
        }

        int actionIndex = event.getActionIndex();
        if (actionIndex < 0 || actionIndex >= event.getPointerCount()) {
            return false;
        }

        boolean isHover = (actionMasked == MotionEvent.ACTION_HOVER_ENTER ||
                actionMasked == MotionEvent.ACTION_HOVER_MOVE ||
                actionMasked == MotionEvent.ACTION_HOVER_EXIT);
        populateSampleFromEvent(event, actionIndex, isHover, tempSample);

        switch (actionMasked) {
            case MotionEvent.ACTION_DOWN:
                return handlePointerDown(tempSample, true, xOffset, yOffset, streamWidth, streamHeight);

            case MotionEvent.ACTION_POINTER_DOWN:
                return handlePointerDown(tempSample, false, xOffset, yOffset, streamWidth, streamHeight);

            case MotionEvent.ACTION_UP:
                return handlePointerUp(tempSample, true, isCanceledFlag, xOffset, yOffset, streamWidth, streamHeight);

            case MotionEvent.ACTION_POINTER_UP:
                return handlePointerUp(tempSample, false, isCanceledFlag, xOffset, yOffset, streamWidth, streamHeight);

            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                return handleHover(tempSample, false, xOffset, yOffset, streamWidth, streamHeight);

            case MotionEvent.ACTION_HOVER_EXIT:
                return handleHover(tempSample, true, xOffset, yOffset, streamWidth, streamHeight);

            default:
                return false;
        }
    }

    boolean handleCancelAll() {
        if (hostUnsupported) {
            return false;
        }
        if (activePointers.size() == 0) {
            return true;
        }

        activePointers.clear();
        int ret = sender.sendTouchEvent(
                MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL, 0,
                0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
                MoonBridge.LI_ROT_UNKNOWN);
        if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
            markHostUnsupported();
            return false;
        }
        return true;
    }

    boolean handlePointerDown(PointerSample sample, boolean isPrimaryDown,
                              float xOffset, float yOffset, int streamWidth, int streamHeight) {
        if (hostUnsupported || streamWidth <= 0 || streamHeight <= 0) {
            return false;
        }
        if (!isFingerToolType(sample.toolType)) {
            return false;
        }

        // A new primary ACTION_DOWN means no prior touches should remain active on screen.
        // Clean up any stale pointers left behind by missed UP/CANCEL events.
        if (isPrimaryDown && activePointers.size() > 0) {
            cancelAllTouches();
            if (hostUnsupported) {
                return false;
            }
        }

        int ret = sendSample(MoonBridge.LI_TOUCH_EVENT_DOWN, sample, xOffset, yOffset, streamWidth, streamHeight);
        if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
            markHostUnsupported();
            return false;
        }
        if (ret == 0) {
            activePointers.put(sample.pointerId, true);
        }
        return true;
    }

    boolean handlePointerUp(PointerSample sample, boolean isLastPointerUp, boolean isCanceledFlag,
                            float xOffset, float yOffset, int streamWidth, int streamHeight) {
        if (hostUnsupported || streamWidth <= 0 || streamHeight <= 0) {
            return false;
        }

        boolean wasActive = activePointers.get(sample.pointerId, false);
        if (!wasActive && !isFingerToolType(sample.toolType)) {
            return false;
        }

        if (wasActive) {
            activePointers.delete(sample.pointerId);
            int ret;
            if (isCanceledFlag) {
                ret = sender.sendTouchEvent(
                        MoonBridge.LI_TOUCH_EVENT_CANCEL, sample.pointerId,
                        0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
                        MoonBridge.LI_ROT_UNKNOWN);
            }
            else {
                ret = sendSample(MoonBridge.LI_TOUCH_EVENT_UP, sample, xOffset, yOffset, streamWidth, streamHeight);
            }

            if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
                markHostUnsupported();
                return false;
            }
        }

        // ACTION_UP signals the last finger has lifted. Cancel any orphaned pointers to prevent stuck touches.
        if (isLastPointerUp && activePointers.size() > 0) {
            cancelAllTouches();
            if (hostUnsupported) {
                return false;
            }
        }

        return wasActive || isFingerToolType(sample.toolType);
    }

    boolean handleMove(PointerSample[] samples, int count,
                       float xOffset, float yOffset, int streamWidth, int streamHeight) {
        if (hostUnsupported || streamWidth <= 0 || streamHeight <= 0) {
            return false;
        }

        seenPointers.clear();
        boolean handledAnyFinger = false;

        for (int i = 0; i < count; i++) {
            PointerSample sample = samples[i];
            if (!isFingerToolType(sample.toolType)) {
                continue;
            }

            handledAnyFinger = true;
            seenPointers.put(sample.pointerId, true);

            boolean alreadyActive = activePointers.get(sample.pointerId, false);
            byte eventType = alreadyActive ? MoonBridge.LI_TOUCH_EVENT_MOVE : MoonBridge.LI_TOUCH_EVENT_DOWN;
            int ret = sendSample(eventType, sample, xOffset, yOffset, streamWidth, streamHeight);
            if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
                markHostUnsupported();
                return false;
            }
            if (!alreadyActive && ret == 0) {
                activePointers.put(sample.pointerId, true);
            }
        }

        // Reconcile any active pointers missing from this MOVE frame (missed ACTION_POINTER_UP).
        for (int i = activePointers.size() - 1; i >= 0; i--) {
            int activeId = activePointers.keyAt(i);
            if (!seenPointers.get(activeId, false)) {
                activePointers.delete(activeId);
                handledAnyFinger = true;
                int ret = sender.sendTouchEvent(
                        MoonBridge.LI_TOUCH_EVENT_CANCEL, activeId,
                        0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
                        MoonBridge.LI_ROT_UNKNOWN);
                if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
                    markHostUnsupported();
                    return false;
                }
            }
        }

        return handledAnyFinger;
    }

    boolean handleHover(PointerSample sample, boolean isLeave,
                        float xOffset, float yOffset, int streamWidth, int streamHeight) {
        if (hostUnsupported || streamWidth <= 0 || streamHeight <= 0) {
            return false;
        }
        if (!isFingerToolType(sample.toolType)) {
            return false;
        }

        byte eventType = isLeave ? MoonBridge.LI_TOUCH_EVENT_HOVER_LEAVE : MoonBridge.LI_TOUCH_EVENT_HOVER;
        int ret = sendSample(eventType, sample, xOffset, yOffset, streamWidth, streamHeight);
        if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
            markHostUnsupported();
            return false;
        }
        return true;
    }

    private int sendSample(byte eventType, PointerSample sample,
                           float xOffset, float yOffset, int streamWidth, int streamHeight) {
        float normalizedX = normalizeCoordinate(sample.rawX + xOffset, streamWidth);
        float normalizedY = normalizeCoordinate(sample.rawY + yOffset, streamHeight);
        float pressure = clampUnit(sample.pressureOrDistance);
        normalizeContactArea(
                sample.contactMajorPx,
                sample.contactMinorPx,
                sample.orientationRadians,
                sample.hasOrientationRange,
                streamWidth,
                streamHeight,
                tempContactArea);
        short rotation = normalizeRotationDegrees(sample.orientationRadians, sample.hasOrientationRange);

        return sender.sendTouchEvent(
                eventType,
                sample.pointerId,
                normalizedX,
                normalizedY,
                pressure,
                tempContactArea[0],
                tempContactArea[1],
                rotation);
    }

    private void markHostUnsupported() {
        activePointers.clear();
        if (!hostUnsupported) {
            hostUnsupported = true;
            if (unsupportedListener != null) {
                unsupportedListener.onHostUnsupported();
            }
        }
    }

    private void ensureMoveSampleCapacity(int count) {
        if (count <= moveSamples.length) {
            return;
        }
        PointerSample[] expanded = new PointerSample[count];
        System.arraycopy(moveSamples, 0, expanded, 0, moveSamples.length);
        for (int i = moveSamples.length; i < count; i++) {
            expanded[i] = new PointerSample();
        }
        moveSamples = expanded;
    }

    private static void populateSampleFromEvent(MotionEvent event, int pointerIndex,
                                                boolean isHover, PointerSample out) {
        InputDevice device = event.getDevice();
        int source = event.getSource();

        out.pointerId = event.getPointerId(pointerIndex);
        out.toolType = event.getToolType(pointerIndex);
        out.rawX = event.getX(pointerIndex);
        out.rawY = event.getY(pointerIndex);

        if (isHover) {
            float distance = 0.0f;
            if (device != null) {
                InputDevice.MotionRange distanceRange = device.getMotionRange(MotionEvent.AXIS_DISTANCE, source);
                if (distanceRange != null && distanceRange.getRange() > 0.0f) {
                    distance = normalizeHoverDistance(
                            event.getAxisValue(MotionEvent.AXIS_DISTANCE, pointerIndex),
                            distanceRange.getMin(),
                            distanceRange.getRange());
                }
            }
            out.pressureOrDistance = distance;
            out.contactMajorPx = event.getToolMajor(pointerIndex);
            out.contactMinorPx = event.getToolMinor(pointerIndex);
        }
        else {
            out.pressureOrDistance = clampUnit(event.getPressure(pointerIndex));
            out.contactMajorPx = event.getTouchMajor(pointerIndex);
            out.contactMinorPx = event.getTouchMinor(pointerIndex);
        }

        out.hasOrientationRange = (device != null &&
                device.getMotionRange(MotionEvent.AXIS_ORIENTATION, source) != null);
        out.orientationRadians = out.hasOrientationRange ? event.getOrientation(pointerIndex) : 0.0f;
    }

    public static boolean isFingerToolType(int toolType) {
        return toolType == MotionEvent.TOOL_TYPE_FINGER || toolType == MotionEvent.TOOL_TYPE_UNKNOWN;
    }

    public static float normalizeCoordinate(float viewRelativeCoord, int streamDimension) {
        if (streamDimension <= 0 || Float.isNaN(viewRelativeCoord) || Float.isInfinite(viewRelativeCoord)) {
            return 0.0f;
        }
        return clampUnit(viewRelativeCoord / (float) streamDimension);
    }

    public static float normalizeHoverDistance(float rawDistance, float rangeMin, float rangeSpan) {
        if (rangeSpan <= 0.0f || Float.isNaN(rawDistance) || Float.isInfinite(rawDistance)) {
            return 0.0f;
        }
        return clampUnit((rawDistance - rangeMin) / rangeSpan);
    }

    public static float clampUnit(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return 0.0f;
        }
        if (value < 0.0f) {
            return 0.0f;
        }
        if (value > 1.0f) {
            return 1.0f;
        }
        return value;
    }

    public static short normalizeRotationDegrees(float orientationRadians, boolean hasOrientationRange) {
        if (!hasOrientationRange || Float.isNaN(orientationRadians) || Float.isInfinite(orientationRadians)) {
            return MoonBridge.LI_ROT_UNKNOWN;
        }
        int degrees = Math.round((float) Math.toDegrees(orientationRadians)) % 360;
        if (degrees < 0) {
            degrees += 360;
        }
        return (short) degrees;
    }

    /**
     * Normalizes an ellipse contact area in pixels into normalized stream dimensions [0.0, 1.0].
     * Per Limelight.h, orientation 0 is vertical (Y axis) and unknown minor axis copies major axis.
     */
    public static void normalizeContactArea(float majorPx, float minorPx,
                                            float orientationRadians, boolean hasOrientationRange,
                                            int streamWidth, int streamHeight,
                                            float[] outMajorMinor) {
        if (streamWidth <= 0 || streamHeight <= 0 ||
                Float.isNaN(majorPx) || Float.isInfinite(majorPx) || majorPx <= 0.0f) {
            outMajorMinor[0] = 0.0f;
            outMajorMinor[1] = 0.0f;
            return;
        }

        float effectiveMinorPx = minorPx;
        if (Float.isNaN(effectiveMinorPx) || Float.isInfinite(effectiveMinorPx) || effectiveMinorPx <= 0.0f) {
            // Per Limelight.h: pass the same value for major and minor if minor is unavailable.
            effectiveMinorPx = majorPx;
        }

        double theta = (hasOrientationRange && !Float.isNaN(orientationRadians) && !Float.isInfinite(orientationRadians))
                ? orientationRadians
                : (Math.PI / 4.0);

        double sinTheta = Math.sin(theta);
        double cosTheta = Math.cos(theta);

        // 0 radians aligns the major axis with the Y axis; minor axis is orthogonal (rotated 90 deg).
        double majorNormX = Math.min(Math.abs(majorPx * sinTheta), streamWidth) / streamWidth;
        double majorNormY = Math.min(Math.abs(majorPx * cosTheta), streamHeight) / streamHeight;
        double minorNormX = Math.min(Math.abs(effectiveMinorPx * cosTheta), streamWidth) / streamWidth;
        double minorNormY = Math.min(Math.abs(effectiveMinorPx * sinTheta), streamHeight) / streamHeight;

        outMajorMinor[0] = clampUnit((float) Math.hypot(majorNormX, majorNormY));
        outMajorMinor[1] = clampUnit((float) Math.hypot(minorNormX, minorNormY));
    }
}
