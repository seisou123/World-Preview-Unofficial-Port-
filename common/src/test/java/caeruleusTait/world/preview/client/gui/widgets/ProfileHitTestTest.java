package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.analysis.AnalysisDataState;
import caeruleusTait.world.preview.backend.analysis.ProfilePoint;
import caeruleusTait.world.preview.backend.analysis.ProfileRequest;
import caeruleusTait.world.preview.backend.analysis.ProfileResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProfileHitTestTest {
    @Test void mapsBoundariesAndNearestColumns() {
        assertEquals(0, ProfileHitTest.hitIndex(10, 20, 10, 30, 20, 40, 3));
        assertEquals(1, ProfileHitTest.hitIndex(20, 30, 10, 30, 20, 40, 3));
        assertEquals(2, ProfileHitTest.hitIndex(30, 40, 10, 30, 20, 40, 3));
    }

    @Test void rejectsOutsideOrDegenerateBoundsAndEmptyData() {
        assertEquals(-1, ProfileHitTest.hitIndex(9, 20, 10, 30, 20, 40, 3));
        assertEquals(-1, ProfileHitTest.hitIndex(20, 41, 10, 30, 20, 40, 3));
        assertEquals(-1, ProfileHitTest.hitIndex(10, 20, 10, 10, 20, 40, 3));
        assertEquals(-1, ProfileHitTest.hitIndex(10, 20, 10, 30, 20, 40, 0));
    }

    @Test void realChartLeavesHeaderControlsAloneAndOnlyExposesDrawnSamples() {
        ProfileChart chart = new ProfileChart(10, 20, 160, 120);
        ProfileRequest request = new ProfileRequest(0, 0, 1, 0, 0, 0, 1, false);
        ProfilePoint left = new ProfilePoint(0, 64, 0, (short) 1, (short) 81, AnalysisDataState.SAMPLED);
        ProfilePoint right = new ProfilePoint(1, 64, 0, (short) 2, (short) 77, AnalysisDataState.SAMPLED);
        chart.setResult(new ProfileResult(request, List.of(left), AnalysisDataState.PENDING, ""));
        assertNull(chart.hitPoint(18, 44));
        chart.setResult(new ProfileResult(request, List.of(left, right), AnalysisDataState.SAMPLED, ""));
        assertFalse(chart.isMouseOver(132, 30), "Direction button must win vanilla hit testing");
        assertNull(chart.hitPoint(132, 30));
        assertSame(left, chart.hitPoint(18, 44));
        assertSame(right, chart.hitPoint(162, 128));
        chart.setVisible(false);
        assertNull(chart.hitPoint(18, 44));
        chart.setVisible(true);
        chart.setResult(null);
        assertNull(chart.hitPoint(18, 44));
    }

    @Test void returnsOnlySampleValidityAsExplicitSaveGate() {
        ProfileResult result = new ProfileResult(new ProfileRequest(0, 0, 1, 0, 0, 0, 1, false), List.of(
                new ProfilePoint(0, 64, 0, (short) 1, (short) 64, AnalysisDataState.SAMPLED),
                new ProfilePoint(1, 64, 0, (short) 0, (short) 0, AnalysisDataState.PENDING)),
                AnalysisDataState.PENDING, "");
        ProfilePoint sampled = ProfileHitTest.hitPoint(result, 10, 20, 10, 30, 20, 40);
        ProfilePoint pending = ProfileHitTest.hitPoint(result, 30, 40, 10, 30, 20, 40);
        assertTrue(ProfileHitTest.isValidSample(sampled));
        assertFalse(ProfileHitTest.isValidSample(pending));
        assertFalse(ProfileHitTest.isValidSample(null));
    }
}
