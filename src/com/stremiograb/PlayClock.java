package com.stremiograb;

/**
 * Works out where a video is in a player that only shows the time along with its controls:
 * Stremio's and MX Player's: the last time seen, plus how long it has played since. All in milliseconds.
 */
final class PlayClock {
    private long position = -1; // at the moment in since; -1 while unknown
    private long since;
    private long duration;
    private double speed = 1;
    private boolean playing;
    private boolean lost; // it went on to another video

    /** For a new video, from where it starts, or -1 if that isn't known. */
    void reset(long start) {
        position = start;
        duration = 0;
        speed = 1;
        playing = lost = false;
    }

    /** Returns whether this stopped it. */
    boolean setPlaying(boolean on, long now) {
        if (on == playing) return false;
        if (position >= 0) position = at(now);
        since = now;
        playing = on;
        return !on;
    }

    /** 1 for normal. */
    void setSpeed(double to, long now) {
        if (position >= 0) position = at(now);
        since = now;
        speed = to;
    }

    double speed() {
        return speed;
    }

    /** The player's controls showed this, or StremioSession heard it. */
    void seen(long shown, long total, long now) {
        if (duration > 0 && Math.abs(total - duration) > 2000) lost = true;
        duration = total;
        position = shown;
        since = now;
    }

    /** The player went on to another video, so the time is no longer this one's. */
    void lose() {
        lost = true;
    }

    /** -1 if it isn't known. */
    long at(long now) {
        if (lost || position < 0) return -1;
        long p = playing ? position + (long) ((now - since) * speed) : position;
        return duration > 0 ? Math.min(p, duration) : p;
    }

    boolean isPlaying() {
        return playing;
    }

    /** 0 if it isn't known. */
    long duration() {
        return duration;
    }
}
