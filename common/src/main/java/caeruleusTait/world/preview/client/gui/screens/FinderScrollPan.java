package caeruleusTait.world.preview.client.gui.screens;

/** Frame-clocked pixel scrolling, following the existing list's pan and wheel animation. */
final class FinderScrollPan {
    private boolean active, gliding;
    private double anchorY, offset, target;
    private long lastMs;

    double position() { return offset; }
    boolean active() { return active; }
    boolean moving() { return active || gliding; }

    /** Freeze the rendered position when the current gesture ends. */
    void end() { active = gliding = false; target = offset; }

    void set(double position, double max) {
        offset = clamp(position, max);
        end();
    }

    boolean begin(double mouseY, double max, long nowMs) {
        set(offset, max);
        if (max <= 0) return false;
        active = true;
        anchorY = mouseY;
        lastMs = nowMs;
        return true;
    }

    void wheel(double deltaPixels, double max, long nowMs) {
        if (deltaPixels == 0) return;
        double base = gliding ? target : offset;
        if (!gliding) lastMs = nowMs;
        active = false;
        offset = clamp(offset, max);
        target = clamp(base + deltaPixels, max);
        gliding = target != offset;
    }

    double advance(double mouseY, long nowMs, double max) {
        offset = clamp(offset, max);
        target = clamp(target, max);
        if (max <= 0) { end(); return offset; }
        long dt = Math.max(0, Math.min(100, nowMs - lastMs));
        lastMs = nowMs;
        if (active) {
            double displacement = mouseY - anchorY;
            double speed = Math.copySign(Math.min(480.0, Math.max(0, Math.abs(displacement) - 3.0) * 12.0), displacement);
            offset = clamp(offset + speed * dt / 1000.0, max);
            target = offset;
        } else if (gliding) {
            offset += (target - offset) * (1.0 - Math.exp(-dt / 60.0));
            if (Math.abs(target - offset) < 0.01) { offset = target; end(); }
        }
        return offset;
    }

    private static double clamp(double value, double max) { return Math.max(0, Math.min(value, Math.max(0, max))); }
}
