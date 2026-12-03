package app.deskdiary.android;

final class DarkScreenControl {
    private static final double DARK_LUX = 10;
    private static final long DARK_MILLIS = 5000;

    private long darkSince = -1;
    private boolean handledDarkness;

    boolean observe(double lux, long now) {
        if (!Double.isFinite(lux) || lux < 0) {
            resetDelay();
            return false;
        }
        if (lux >= DARK_LUX) {
            rearm();
            return false;
        }
        if (handledDarkness) return false;
        if (darkSince < 0) darkSince = now;
        if (now - darkSince < DARK_MILLIS) return false;

        handledDarkness = true;
        resetDelay();
        return true;
    }

    void resetDelay() {
        darkSince = -1;
    }

    void rearm() {
        handledDarkness = false;
        resetDelay();
    }
}
