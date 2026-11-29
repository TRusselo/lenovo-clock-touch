// SPDX-License-Identifier: MIT
package lenovotouch;

import lenovotouch.MotionRecognizer.Pose;

public final class RotationPolicyTest {
    public static void main(String[] args) {
        Pose left = RotationPolicy.side("Left side down");
        Pose right = RotationPolicy.side("Right side down");
        assert left == Pose.LEFT_SIDE && right == Pose.RIGHT_SIDE;
        assert RotationPolicy.side(null) == Pose.LEFT_SIDE; // default

        // Upright is always landscape; the chosen side is portrait; anything else leaves it alone.
        assert RotationPolicy.rotationFor(Pose.UPRIGHT, left) == RotationPolicy.LANDSCAPE;
        assert RotationPolicy.rotationFor(Pose.LEFT_SIDE, left) == RotationPolicy.LEFT_SIDE_DOWN;
        assert RotationPolicy.rotationFor(Pose.RIGHT_SIDE, left) == -1;
        assert RotationPolicy.rotationFor(Pose.FACE_DOWN, left) == -1;
        assert RotationPolicy.rotationFor(Pose.RIGHT_SIDE, right) == RotationPolicy.RIGHT_SIDE_DOWN;
        assert RotationPolicy.rotationFor(Pose.LEFT_SIDE, right) == -1;
        assert RotationPolicy.rotationFor(null, right) == -1;

        // The two portraits are opposite, and neither is landscape.
        assert RotationPolicy.LEFT_SIDE_DOWN != RotationPolicy.RIGHT_SIDE_DOWN;
        assert (RotationPolicy.LEFT_SIDE_DOWN + 2) % 4 == RotationPolicy.RIGHT_SIDE_DOWN;
        assert RotationPolicy.LEFT_SIDE_DOWN % 2 == 0 && RotationPolicy.LANDSCAPE % 2 == 1;

        // Saved originals: a leftover portrait lock is restored as landscape; anything else as found.
        assert "1".equals(ScreenRotator.originalUserRotation("0", "0"));
        assert "1".equals(ScreenRotator.originalUserRotation("0", "2"));
        assert "1".equals(ScreenRotator.originalUserRotation("0", "1"));
        assert "0".equals(ScreenRotator.originalUserRotation("1", "0"));   // auto-rotate on: keep as found
        assert ScreenRotator.originalUserRotation(null, null) == null;

        // Upright is not a gesture.
        assert LenovoClockTouchPlugin.triggerIdForPose(Pose.UPRIGHT) == null;
        assert "leftSide".equals(LenovoClockTouchPlugin.triggerIdForPose(Pose.LEFT_SIDE));
    }
}
