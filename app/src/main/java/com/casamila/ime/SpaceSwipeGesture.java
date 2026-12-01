package com.casamila.ime;

/** Gesture decision state shared by the space key and host tests; it never performs an input action. */
final class SpaceSwipeGesture {
    enum Direction { NONE, LEFT, RIGHT, UP, DOWN }

    private final float slop, horizontalThreshold, upThreshold, downThreshold;
    private float downX, downY;
    private boolean active, moved;
    private Direction direction = Direction.NONE;

    SpaceSwipeGesture(float slop, float horizontalThreshold, float upThreshold, float downThreshold) {
        if (slop < 0 || horizontalThreshold <= 0 || upThreshold <= 0 || downThreshold <= 0)
            throw new IllegalArgumentException("Gesture thresholds must be positive");
        this.slop = slop;
        this.horizontalThreshold = horizontalThreshold;
        this.upThreshold = upThreshold;
        this.downThreshold = downThreshold;
    }

    void down(float x, float y) {
        downX = x; downY = y;
        active = true; moved = false; direction = Direction.NONE;
    }

    Direction move(float x, float y) {
        if (!active) return Direction.NONE;
        float dx = x - downX, dy = y - downY;
        if (Math.abs(dx) > slop || Math.abs(dy) > slop) moved = true;
        if (direction == Direction.NONE) {
            if (Math.abs(dx) >= horizontalThreshold && Math.abs(dx) > Math.abs(dy) * 1.4f)
                direction = dx < 0 ? Direction.LEFT : Direction.RIGHT;
            else if (dy <= -upThreshold && Math.abs(dy) > Math.abs(dx) * 1.3f)
                direction = Direction.UP;
            else if (dy >= downThreshold && Math.abs(dy) > Math.abs(dx) * 1.3f)
                direction = Direction.DOWN;
        }
        return direction;
    }

    /** Always consider the final pointer position, even when Android delivered no intermediate MOVE. */
    Direction release(float x, float y) {
        if (!active) return Direction.NONE;
        Direction result = move(x, y);
        active = false;
        return result;
    }

    boolean moved() { return moved; }
    boolean holdAllowed() { return active && !moved && direction == Direction.NONE; }

    void cancel() {
        active = false;
        direction = Direction.NONE;
    }
}
