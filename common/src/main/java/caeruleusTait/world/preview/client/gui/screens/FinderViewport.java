package caeruleusTait.world.preview.client.gui.screens;

/** Pixel geometry shared by the virtualized finder lists and their scrollbars. */
record FinderViewport(int top, int bottom, int pitch, int columns, int rowHeight) {
    FinderViewport(int top, int bottom, int pitch, int columns) { this(top, bottom, pitch, columns, pitch); }
    int height() { return Math.max(0, bottom - top); }
    int poolSize() { return height() == 0 ? 0 : ((height() + pitch - 1) / pitch + 1) * columns; }
    private long contentHeight(int count) { return count <= 0 ? 0 : ((count + (long) columns - 1) / columns - 1) * pitch + rowHeight; }
    double maxOffset(int count) { return height() == 0 ? 0 : Math.max(0, contentHeight(count) - height()); }
    double clamp(double offset, int count) { return Math.max(0, Math.min(offset, maxOffset(count))); }
    private long pixel(double offset) { return Math.round(Math.max(0, offset)); }
    int firstIndex(double offset) { return (int) (pixel(offset) / pitch * columns); }
    int slotY(int slot, double offset) { return top + slot / columns * pitch - (int) (pixel(offset) % pitch); }
    boolean intersects(int y, int h) { return height() > 0 && y < bottom && y + h > top; }
    int visibleEnd(double offset, int count) {
        if (height() == 0) return 0;
        return (int) Math.min(count, ((pixel(offset) + height() + pitch - 1) / pitch) * columns);
    }
    int thumbHeight(int count) {
        int track = height();
        if (maxOffset(count) == 0 || track <= 1) return track;
        return Math.min(track - 1, Math.max(10, (int) ((double) track * track / contentHeight(count))));
    }
    double thumbPosition(double offset, int count) {
        double max = maxOffset(count);
        return max == 0 ? top : top + (height() - thumbHeight(count)) * clamp(offset, count) / max;
    }
    double grabOffset(double mouseY, double offset, int count) {
        double thumb = thumbPosition(offset, count);
        int drawnTop = (int) Math.round(thumb), h = thumbHeight(count);
        return mouseY >= drawnTop && mouseY < drawnTop + h ? mouseY - thumb : h / 2.0;
    }
    double offsetAt(double thumbY, int count) {
        int travel = height() - thumbHeight(count);
        return travel <= 0 ? 0 : clamp((thumbY - top) * maxOffset(count) / travel, count);
    }
}
