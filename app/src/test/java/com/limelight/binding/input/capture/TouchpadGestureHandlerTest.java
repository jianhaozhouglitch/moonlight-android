package com.limelight.binding.input.capture;

import com.limelight.nvstream.input.MouseButtonPacket;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TouchpadGestureHandlerTest {
    private static final class RecordingCallbacks implements TouchpadGestureHandler.Callbacks {
        int totalMoveX;
        int totalMoveY;
        int totalScrollV;
        int totalScrollH;
        final List<Byte> buttonDowns = new ArrayList<>();
        final List<Byte> buttonUps = new ArrayList<>();
        final List<Short> pinchDeltas = new ArrayList<>();
        int pinchEndCount;

        @Override
        public void onPointerMove(short deltaX, short deltaY) {
            totalMoveX += deltaX;
            totalMoveY += deltaY;
        }

        @Override
        public void onMouseButtonDown(byte button) {
            buttonDowns.add(button);
        }

        @Override
        public void onMouseButtonUp(byte button) {
            buttonUps.add(button);
        }

        @Override
        public void onScroll(short vScrollDelta, short hScrollDelta) {
            totalScrollV += vScrollDelta;
            totalScrollH += hScrollDelta;
        }

        @Override
        public void onPinchZoom(short wheelDelta) {
            pinchDeltas.add(wheelDelta);
        }

        @Override
        public void onPinchEnd() {
            pinchEndCount++;
        }
    }

    @Test
    public void singleFingerMoveRespectsSensitivityScale() {
        RecordingCallbacks cb1 = new RecordingCallbacks();
        TouchpadGestureHandler h1 = new TouchpadGestureHandler(cb1, null);
        h1.onPrimaryDown(0, 10f, 10f, 100L, false);
        h1.onSingleFingerMove(0, 15f, 10f, 120L);
        h1.onSingleFingerMove(0, 20f, 10f, 140L);
        h1.onAllPointersUp(160L);

        RecordingCallbacks cb2 = new RecordingCallbacks();
        TouchpadGestureHandler h2 = new TouchpadGestureHandler(cb2, null);
        h2.setSensitivityScales(2.0f, 1.0f, 1.0f);
        h2.onPrimaryDown(0, 10f, 10f, 100L, false);
        h2.onSingleFingerMove(0, 15f, 10f, 120L);
        h2.onSingleFingerMove(0, 20f, 10f, 140L);
        h2.onAllPointersUp(160L);

        assertTrue(cb1.totalMoveX > 0);
        assertEquals(0, cb1.totalMoveY);
        assertTrue(cb2.totalMoveX >= cb1.totalMoveX * 2 - 2);
        assertTrue(cb1.buttonDowns.isEmpty());
    }

    @Test
    public void singleFingerTapTriggersLeftClickAndPhysicalButtonSuppressesTap() {
        RecordingCallbacks cb = new RecordingCallbacks();
        TouchpadGestureHandler handler = new TouchpadGestureHandler(cb, null);
        handler.onPrimaryDown(0, 20f, 20f, 100L, false);
        handler.onAllPointersUp(180L);

        assertEquals(1, cb.buttonDowns.size());
        assertEquals(Byte.valueOf(MouseButtonPacket.BUTTON_LEFT), cb.buttonDowns.get(0));
        assertEquals(1, cb.buttonUps.size());
        assertEquals(Byte.valueOf(MouseButtonPacket.BUTTON_LEFT), cb.buttonUps.get(0));

        // Physical clickpad click must not synthesize an extra soft tap
        RecordingCallbacks cbPhys = new RecordingCallbacks();
        TouchpadGestureHandler hPhys = new TouchpadGestureHandler(cbPhys, null);
        hPhys.onPrimaryDown(0, 20f, 20f, 100L, true);
        hPhys.onAllPointersUp(180L);
        assertTrue(cbPhys.buttonDowns.isEmpty());
    }

    @Test
    public void twoFingerTapTriggersRightClick() {
        RecordingCallbacks cb = new RecordingCallbacks();
        TouchpadGestureHandler handler = new TouchpadGestureHandler(cb, null);
        handler.onPrimaryDown(0, 20f, 20f, 100L, false);
        handler.onTwoFingersDown(0, 20f, 20f, 1, 35f, 20f, 110L);
        handler.onPointerUp(1, 170L);
        handler.onAllPointersUp(190L);

        assertEquals(1, cb.buttonDowns.size());
        assertEquals(Byte.valueOf(MouseButtonPacket.BUTTON_RIGHT), cb.buttonDowns.get(0));
        assertEquals(1, cb.buttonUps.size());
        assertEquals(Byte.valueOf(MouseButtonPacket.BUTTON_RIGHT), cb.buttonUps.get(0));
    }

    @Test
    public void twoFingerParallelSwipeProducesNaturalScroll() {
        RecordingCallbacks cb = new RecordingCallbacks();
        TouchpadGestureHandler handler = new TouchpadGestureHandler(cb, null);
        handler.onPrimaryDown(0, 20f, 10f, 100L, false);
        handler.onTwoFingersDown(0, 20f, 10f, 1, 35f, 10f, 110L);
        // Swipe both fingers down (+Y) -> positive vertical scroll (natural scroll)
        handler.onTwoFingerMove(20f, 15f, 35f, 15f, 130L);
        handler.onTwoFingerMove(20f, 22f, 35f, 22f, 150L);
        handler.onPointerUp(1, 170L);
        handler.onAllPointersUp(180L);

        assertTrue(cb.totalScrollV > 0);
        assertEquals(0, cb.totalScrollH);
        assertTrue(cb.pinchDeltas.isEmpty());

        // Swipe both fingers right (+X) -> negative horizontal scroll (natural scroll)
        RecordingCallbacks cbH = new RecordingCallbacks();
        TouchpadGestureHandler handlerH = new TouchpadGestureHandler(cbH, null);
        handlerH.onPrimaryDown(0, 20f, 20f, 200L, false);
        handlerH.onTwoFingersDown(0, 20f, 20f, 1, 20f, 35f, 210L);
        handlerH.onTwoFingerMove(26f, 20f, 26f, 35f, 230L);
        handlerH.onTwoFingerMove(32f, 20f, 32f, 35f, 250L);
        handlerH.onPointerUp(1, 270L);
        handlerH.onAllPointersUp(280L);

        assertEquals(0, cbH.totalScrollV);
        assertTrue(cbH.totalScrollH < 0);
    }

    @Test
    public void twoFingerSpreadAndPinchEmitZoomStepsAndEndCallback() {
        // Spread apart -> positive wheel steps (zoom in)
        RecordingCallbacks cbOut = new RecordingCallbacks();
        TouchpadGestureHandler hOut = new TouchpadGestureHandler(cbOut, null);
        hOut.onPrimaryDown(0, 25f, 20f, 100L, false);
        hOut.onTwoFingersDown(0, 25f, 20f, 1, 35f, 20f, 110L); // dist = 10mm
        hOut.onTwoFingerMove(20f, 20f, 40f, 20f, 130L);        // dist = 20mm
        hOut.onPointerUp(1, 150L);
        hOut.onAllPointersUp(160L);

        int sumOut = 0;
        for (short s : cbOut.pinchDeltas) {
            sumOut += s;
        }
        assertTrue("Expected positive zoom-in wheel delta", sumOut >= 120);
        assertEquals(1, cbOut.pinchEndCount);
        assertEquals(0, cbOut.totalScrollV);

        // Pinch together -> negative wheel steps (zoom out)
        RecordingCallbacks cbIn = new RecordingCallbacks();
        TouchpadGestureHandler hIn = new TouchpadGestureHandler(cbIn, null);
        hIn.onPrimaryDown(0, 15f, 20f, 200L, false);
        hIn.onTwoFingersDown(0, 15f, 20f, 1, 45f, 20f, 210L);  // dist = 30mm
        hIn.onTwoFingerMove(22.5f, 20f, 37.5f, 20f, 230L);     // dist = 15mm
        hIn.onPointerUp(1, 250L);
        hIn.onAllPointersUp(260L);

        int sumIn = 0;
        for (short s : cbIn.pinchDeltas) {
            sumIn += s;
        }
        assertTrue("Expected negative zoom-out wheel delta", sumIn <= -120);
        assertEquals(1, cbIn.pinchEndCount);
    }

    @Test
    public void physicalButtonHeldWithTwoFingersDragsPointerInsteadOfScrolling() {
        RecordingCallbacks cb = new RecordingCallbacks();
        TouchpadGestureHandler handler = new TouchpadGestureHandler(cb, null);
        handler.onPrimaryDown(0, 10f, 10f, 100L, true);
        handler.onTwoFingersDown(0, 10f, 10f, 1, 30f, 10f, 110L);
        handler.onTwoFingerMove(10f, 10f, 38f, 10f, 130L);
        handler.onTwoFingerMove(10f, 10f, 46f, 10f, 150L);
        handler.onPointerUp(1, 170L);
        handler.onAllPointersUp(180L);

        assertTrue(cb.totalMoveX > 0);
        assertEquals(0, cb.totalScrollV);
        assertEquals(0, cb.totalScrollH);
        assertTrue(cb.pinchDeltas.isEmpty());
    }
}
