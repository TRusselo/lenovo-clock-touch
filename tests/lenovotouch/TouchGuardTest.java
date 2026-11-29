// SPDX-License-Identifier: MIT
package lenovotouch;

public final class TouchGuardTest {
    public static void main(String[] args) {
        TouchGuard g = new TouchGuard(300);

        // No touches: nothing blocked.
        assert !g.blocksTap(1000);
        assert !g.touchedSince(1000);

        // Finger down at 2000: taps while down are blocked.
        g.onTouch(true, 2000);
        assert g.blocksTap(2050);
        assert g.touchedSince(1990);

        // Finger up at 2040: taps within 300 ms after are blocked, later ones are not.
        g.onTouch(false, 2040);
        assert g.blocksTap(2100);
        assert g.blocksTap(2339);
        assert !g.blocksTap(2340);
        assert !g.blocksTap(5000);

        // A sequence that began up to 300 ms after the touch-down is dropped; a later one is not.
        assert g.touchedSince(2200);
        assert !g.touchedSince(2301);

        // A touch-down that arrives after the tap (within the window) drops the sequence at commit.
        g.onTouch(true, 6000);
        g.onTouch(false, 6030);
        assert g.touchedSince(5800);
        assert !g.touchedSince(6400);

        // Repeated "down" reports keep the first down time.
        TouchGuard h = new TouchGuard(300);
        h.onTouch(true, 100);
        h.onTouch(true, 900);
        h.onTouch(false, 950);
        assert !h.touchedSince(500);

        g.reset();
        assert !g.blocksTap(6100);
        assert !g.touchedSince(0);
    }
}
