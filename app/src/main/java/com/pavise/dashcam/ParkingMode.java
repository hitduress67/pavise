package com.pavise.dashcam;

/**
 * Parking mode, v1: low frame rate for a parked car — the decision logic only.
 *
 * The rule: when the phone has been still for a minute, is plugged in to charge
 * and the screen is off, an already-running recording drops to 5 fps. Anything
 * else — motion, unplug, screen on, setting off, recording stopped — returns it
 * to full speed. This class holds no Android state and takes no Android calls,
 * so the rule is unit-testable with plain JUnit and no Robolectric.
 *
 * What this deliberately is NOT:
 * <ul>
 *   <li>Motion-only capture. The engine never sees CPU frames (camera feeds the
 *       encoder surface directly), so detecting motion would need a new frame
 *       path, and pausing the muxer would break the continuous timestamps the
 *       segment rolling depends on. Low frame rate keeps the same encoder, the
 *       same segments and continuous audio.</li>
 *   <li>An auto-start. Nothing here starts recording: {@code recording} is an
 *       input, and when it is false the verdict is always NONE. There is no
 *       receiver, no manifest change and no new permission in this feature.</li>
 *   <li>A frame-rate control. The engine only takes fps as a start-time config
 *       value (see {@code Cfg.fps} in core/src/rec.rs, used once in
 *       {@code open_encoder}); the service applies a decision by restarting the
 *       engine through the supervisor's existing restart path. That costs a
 *       short gap at each transition — see DashcamService.applyParking.</li>
 * </ul>
 */
final class ParkingMode {

    /** Frame rate while parked: enough to see a person walk past, at ~1/6 the frames. */
    static final int PARKING_FPS = 5;
    /** How long the phone must be still before parking mode engages. */
    static final long STILL_MS = 60_000;
    /** How often the service re-checks the parking conditions. */
    static final long TICK_MS = 5_000;

    enum Decision { NONE, ENTER, EXIT }

    static final class Verdict {
        final Decision decision;
        /** Log text: "stationary+charging" on entry, the exit cause on exit. */
        final String reason;

        Verdict(Decision decision, String reason) {
            this.decision = decision;
            this.reason = reason;
        }
    }

    /**
     * @param enabled    the "parking_mode" setting.
     * @param recording  the engine is actually recording right now
     *                   (nativeStatus "running"), not merely wanted.
     * @param charging   plugged in to AC, USB, wireless or dock.
     * @param screenOff  the screen is off.
     * @param stillMs    milliseconds since motion above the noise floor was seen
     *                   (0 when there is no accelerometer to ask).
     * @param active     parking mode is currently engaged.
     */
    static Verdict evaluate(boolean enabled, boolean recording, boolean charging,
                            boolean screenOff, long stillMs, boolean active) {
        if (active) {
            if (!recording) return new Verdict(Decision.EXIT, "recording stopped");
            if (!enabled) return new Verdict(Decision.EXIT, "parking off");
            if (!charging) return new Verdict(Decision.EXIT, "unplugged");
            if (!screenOff) return new Verdict(Decision.EXIT, "screen on");
            if (stillMs < STILL_MS) return new Verdict(Decision.EXIT, "motion");
            return new Verdict(Decision.NONE, "");
        }
        if (!enabled || !recording || !charging || !screenOff) {
            return new Verdict(Decision.NONE, "");
        }
        if (stillMs < STILL_MS) return new Verdict(Decision.NONE, "");
        return new Verdict(Decision.ENTER, "stationary+charging");
    }

    private ParkingMode() {}
}
