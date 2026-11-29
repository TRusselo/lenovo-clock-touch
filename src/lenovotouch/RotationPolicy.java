// SPDX-License-Identifier: MIT
package lenovotouch;

/**
 * Decides the screen rotation from the clock's position, for the "Rotate screen" setting.
 *
 * <p>Android rotation values for this panel (natively portrait 480x800): landscape, the clock's
 * normal look, is {@value #LANDSCAPE}. Standing on the chosen side turns the screen to the portrait
 * that is upright for someone looking at the clock that way; standing it back on its base returns to
 * landscape. Face down and the other side leave the rotation alone.
 */
public final class RotationPolicy {
    public static final int LANDSCAPE = 1;
    /** Portrait for the clock lying on its left side. Checked on the clock 2026-11-29. */
    public static final int LEFT_SIDE_DOWN = 2;
    /** Portrait for the clock lying on its right side. Checked on the clock 2026-11-29. */
    public static final int RIGHT_SIDE_DOWN = 0;

    public static final String OPTION_LEFT = "Left side down";
    public static final String OPTION_RIGHT = "Right side down";

    private RotationPolicy() {}

    /** The side used for rotation, from the {@code rotationSide} setting. */
    public static MotionRecognizer.Pose side(Object setting) {
        return OPTION_RIGHT.equals(setting) ? MotionRecognizer.Pose.RIGHT_SIDE : MotionRecognizer.Pose.LEFT_SIDE;
    }

    /** The rotation for {@code pose}, or -1 to leave the screen as it is. */
    public static int rotationFor(MotionRecognizer.Pose pose, MotionRecognizer.Pose side) {
        if (pose == null) return -1;
        if (pose == MotionRecognizer.Pose.UPRIGHT) return LANDSCAPE;
        if (pose == side) return side == MotionRecognizer.Pose.RIGHT_SIDE ? RIGHT_SIDE_DOWN : LEFT_SIDE_DOWN;
        return -1;
    }
}
