package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.analysis.AnalysisDataState;
import caeruleusTait.world.preview.backend.analysis.ProfilePoint;
import caeruleusTait.world.preview.backend.analysis.ProfileResult;
import org.jetbrains.annotations.Nullable;

/** Shared profile-chart hit mapping for hover details and explicit point actions. */
public final class ProfileHitTest {
    private ProfileHitTest() {}

    public static int hitIndex(int x, int y, int left, int right, int top, int bottom, int pointCount) {
        if (pointCount <= 0 || right <= left || bottom <= top || x < left || x > right || y < top || y > bottom) {
            return -1;
        }
        return Math.min(pointCount - 1, Math.max(0,
                Math.round((x - left) * (pointCount - 1f) / Math.max(1, right - left))));
    }

    @Nullable
    public static ProfilePoint hitPoint(@Nullable ProfileResult result, int x, int y,
                                        int left, int right, int top, int bottom) {
        if (result == null) return null;
        int index = hitIndex(x, y, left, right, top, bottom, result.points().size());
        return index < 0 ? null : result.points().get(index);
    }

    public static boolean isValidSample(@Nullable ProfilePoint point) {
        return point != null && point.state() == AnalysisDataState.SAMPLED;
    }
}
