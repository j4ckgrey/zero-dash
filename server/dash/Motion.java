// One animated value for zero_dash's UI: eases toward its target (exponential, so it is
// frame-rate independent: the same feel at 60 and 120 fps). Dash and the panels step every
// Motion once per rendered frame and keep rendering while any of them still moves.
final class Motion {
    float value;
    private float target;
    private final float tauMs;          // time constant: ~3 tau to settle (60 ms → ~180 ms)

    Motion(float value, float tauMs) {
        this.value = value;
        this.target = value;
        this.tauMs = tauMs;
    }

    void to(float t) { target = t; }

    void snap(float v) { value = v; target = v; }

    float target() { return target; }

    boolean moving() { return value != target; }

    /** Advance by dt; true while still moving. */
    boolean step(float dtMs) {
        if (value == target) return false;
        value = target + (value - target) * (float) Math.exp(-dtMs / tauMs);
        if (Math.abs(value - target) < 0.002f) value = target;
        return true;
    }

    static float lerp(float a, float b, float t) { return a + (b - a) * t; }
}
