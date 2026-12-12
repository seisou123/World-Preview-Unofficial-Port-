// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain.plan;

import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A flat, slot-based schedule of a {@link DensityPlan}.
 *
 * <p>The plan is a recursive DAG: every sample re-enters the graph, and the
 * interpolation marker recomputes its eight cell corners per sample. This
 * schedule turns the graph into a set of straight-line programs over numbered
 * slots, split at the plan's cache markers:</p>
 *
 * <ul>
 *   <li>{@link Scope#POINT}: ordinary nodes, recomputed at every sample.</li>
 *   <li>{@link Scope#COLUMN}: {@code Cache2D}/{@code FlatCache}, memoized per
 *       block column (x, z) — the plan's semantics; the wrapped router values
 *       are y-independent by construction.</li>
 *   <li>{@link Scope#CELL}: {@code CacheOnce}/{@code CacheAllInCell},
 *       memoized per noise cell. {@code CacheAllInCell} is position-keyed in
 *       vanilla, not a cell constant; see {@link DensityPlan}.</li>
 *   <li>{@link Scope#INTERPOLATED}: {@code Interpolated}; its filler is a
 *       child program evaluated at the eight cell corners on cell change, then
 *       mixed with {@link Mth#lerp3} per sample.</li>
 * </ul>
 *
 * <p>Each scoped node is a <b>barrier</b>: its subtree lives in its own child
 * program and is only evaluated on a scope miss. A program is a topological
 * array of {@link Step}s; every step writes one slot and reads earlier slots.
 * That is the shape a GPU backend needs: the op arithmetic is already shared
 * with the plan through {@link DensityPlan#evalOp}, so a shader emitter only
 * has to translate the step array.</p>
 *
 * <p>Single-threaded, like the plan.</p>
 */
public final class DensitySchedule {

    /** Evaluation scope of a step, derived from the plan node's cache marker. */
    public enum Scope {
        POINT, COLUMN, CELL, INTERPOLATED
    }

    private static final int[] NO_INPUTS = new int[0];

    /** Reusable slot reader: the op formula reads inputs through it. */
    private static final class SlotReader implements java.util.function.IntToDoubleFunction {
        private double[] frame;
        private int[] in;

        @Override
        public double applyAsDouble(int index) {
            return frame[in[index]];
        }
    }

    /** One slot write: an op plus the input slots it reads. */
    public static final class Step {
        private final DensityPlan.Node node;
        private final DensityPlan.Op op;
        private final Scope scope;
        private final int out;
        private final int[] in;
        private final Program child;
        private final DensityPlan.Node filler;
        private final double[] corners;

        // Created on first evaluation; a Step belongs to exactly one Program,
        // so the frame reference is stable.
        private SlotReader reader;

        // Scope memo; COLUMN keys on (keyX,keyZ), CELL and INTERPOLATED on
        // the three cell indices.
        private boolean valid;
        private int keyX;
        private int keyY;
        private int keyZ;
        private double memo;

        // Optional precomputed corner lattice for a batch scan.
        private CornerGrid batchGrid;

        private Step(DensityPlan.Node node, DensityPlan.Op op, Scope scope,
                     int out, int[] in, Program child) {
            this.node = node;
            this.op = op;
            this.scope = scope;
            this.out = out;
            this.in = in;
            this.child = child;
            this.filler = child == null ? null : op.inputs[0];
            this.corners = scope == Scope.INTERPOLATED ? new double[8] : null;
        }

        public DensityPlan.Op op() {
            return op;
        }

        public Scope scope() {
            return scope;
        }

        public int out() {
            return out;
        }

        public int[] inputs() {
            return in;
        }

        public int childStepCount() {
            return child == null ? 0 : child.steps.length;
        }
    }

    /** A straight-line, topologically ordered program over slots. */
    private static final class Program {
        private final Step[] steps;
        private final int[] results;
        private final double[] frame;

        private Program(Step[] steps, int[] results) {
            this.steps = steps;
            this.results = results;
            this.frame = new double[steps.length];
        }
    }

    /**
     * Corner values of one {@link Scope#INTERPOLATED} step over a cell
     * region: the lattice is (cellX, cellY, cellZ) boundaries, so each sample
     * inside the region is a trilinear mix of eight stored values. This is the
     * layout the GPU corner pass fills; the CPU reference and the shader must
     * agree on it.
     */
    private static final class CornerGrid {
        private final int baseX;
        private final int baseY;
        private final int baseZ;
        private final int sizeX;
        private final int sizeY;
        private final int sizeZ;
        private final double[] values;

        private CornerGrid(int baseX, int baseY, int baseZ,
                           int sizeX, int sizeY, int sizeZ, double[] values) {
            this.baseX = baseX;
            this.baseY = baseY;
            this.baseZ = baseZ;
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.values = values;
        }

        private double at(int i, int j, int k) {
            return values[(i * sizeZ + k) * sizeY + j];
        }
    }

    /** Handle returned by {@link #prepareGrid}; evaluates inside the region. */
    public static final class BatchRegion {
        private final DensitySchedule schedule;

        private BatchRegion(DensitySchedule schedule) {
            this.schedule = schedule;
        }

        public double sample(int x, int y, int z) {
            return schedule.evalProgram(schedule.rootProgram, x, y, z, true);
        }

    }

    private final DensityPlan plan;
    private final int cellWidth;
    private final int cellHeight;
    private final int minY;
    private final boolean interpolate;
    private final Map<DensityPlan.Node, Program> childPrograms = new IdentityHashMap<>();
    private final List<Program> allPrograms = new ArrayList<>();
    private final List<Step> interpolatedSteps = new ArrayList<>();
    private final Program rootProgram;

    private DensitySchedule(DensityPlan plan) {
        this.plan = plan;
        this.cellWidth = plan.geometry().cellWidth();
        this.cellHeight = plan.geometry().cellHeight();
        this.minY = plan.geometry().minY();
        this.interpolate = plan.geometry().interpolate();
        this.rootProgram = buildProgram(plan.root());
    }

    public static DensitySchedule of(DensityPlan plan) {
        return new DensitySchedule(plan);
    }

    public DensityPlan plan() {
        return plan;
    }

    /** Steps in the top-level program (child programs not included). */
    public int rootStepCount() {
        return rootProgram.steps.length;
    }

    /** Evaluates the scheduled graph at a block position. */
    public double sample(int x, int y, int z) {
        return evalProgram(rootProgram, x, y, z, false);
    }

    /**
     * Precomputes the corner lattice of every interpolated step over a cell
     * region, so subsequent {@link BatchRegion#sample} calls inside the region
     * become trilinear reads instead of eight filler evaluations per cell.
     *
     * <p>The region covers {@code cellCountX * cellWidth} blocks on X and Z
     * from {@code minBlockX/minBlockZ}, and the block-Y band
     * {@code [minBlockY, maxBlockY)}. Samples outside the region fall back to
     * the on-demand path. Single-threaded; the returned handle is valid until
     * the next {@code prepareGrid} call.</p>
     */
    public BatchRegion prepareGrid(int minBlockX, int minBlockZ,
                                   int cellCountX, int cellCountZ,
                                   int minBlockY, int maxBlockY) {
        final int baseCellX = Math.floorDiv(minBlockX, cellWidth);
        final int baseCellZ = Math.floorDiv(minBlockZ, cellWidth);
        final int baseCellY = Math.floorDiv(minBlockY - minY, cellHeight);
        final int topCellY = Math.floorDiv(maxBlockY - 1 - minY, cellHeight);
        final int cellCountY = Math.max(0, topCellY - baseCellY + 1);
        final int sizeX = cellCountX + 1;
        final int sizeY = cellCountY + 1;
        final int sizeZ = cellCountZ + 1;

        for (Step step : interpolatedSteps) {
            step.batchGrid = null;
        }
        if (interpolatedSteps.isEmpty()) {
            return new BatchRegion(this);
        }

        // One fused corner program over all distinct interpolated fillers:
        // shared subexpressions are evaluated once per corner instead of once
        // per interpolator. This union is also the corner kernel a GPU pass
        // would run.
        final List<DensityPlan.Node> fillers = new ArrayList<>();
        final Map<DensityPlan.Node, Integer> resultOf = new IdentityHashMap<>();
        for (Step step : interpolatedSteps) {
            if (!resultOf.containsKey(step.filler)) {
                resultOf.put(step.filler, fillers.size());
                fillers.add(step.filler);
            }
        }
        final Program combined = buildCombinedProgram(fillers);

        final double[][] grids = new double[interpolatedSteps.size()][sizeX * sizeY * sizeZ];
        int index = 0;
        // Y innermost keeps (x,z) fixed, so COLUMN scopes inside the filler
        // are evaluated once per lattice column.
        for (int i = 0; i < sizeX; i++) {
            final int x = (baseCellX + i) * cellWidth;
            for (int k = 0; k < sizeZ; k++) {
                final int z = (baseCellZ + k) * cellWidth;
                for (int j = 0; j < sizeY; j++) {
                    final int y = minY + (baseCellY + j) * cellHeight;
                    final double[] frame = runProgram(combined, x, y, z, false);
                    for (int s = 0; s < interpolatedSteps.size(); s++) {
                        final Step step = interpolatedSteps.get(s);
                        grids[s][index] = frame[combined.results[resultOf.get(step.filler)]];
                    }
                    index++;
                }
            }
        }
        for (int s = 0; s < interpolatedSteps.size(); s++) {
            interpolatedSteps.get(s).batchGrid = new CornerGrid(baseCellX, baseCellY,
                    baseCellZ, sizeX, sizeY, sizeZ, grids[s]);
        }
        return new BatchRegion(this);
    }

    public int programCount() {
        return allPrograms.size();
    }

    public int stepCount() {
        int total = 0;
        for (Program program : allPrograms) {
            total += program.steps.length;
        }
        return total;
    }

    /** Step count per op kind, for the IR dump and GPU coverage checks. */
    public Map<String, Integer> stepCensus() {
        final Map<String, Integer> census = new TreeMap<>();
        for (Program program : allPrograms) {
            for (Step step : program.steps) {
                census.merge(step.op.kind.name(), 1, Integer::sum);
            }
        }
        return census;
    }

    /** Step count per scope, for the scheduler/GPU dump. */
    public Map<String, Integer> scopeCensus() {
        final Map<String, Integer> census = new TreeMap<>();
        for (Program program : allPrograms) {
            for (Step step : program.steps) {
                census.merge(step.scope.name(), 1, Integer::sum);
            }
        }
        return census;
    }

    private Program buildProgram(DensityPlan.Node root) {
        final List<Step> steps = new ArrayList<>();
        final Map<DensityPlan.Node, Integer> slots = new IdentityHashMap<>();
        final int result = visit(root, steps, slots);
        final Program program = new Program(steps.toArray(new Step[0]), new int[]{result});
        allPrograms.add(program);
        return program;
    }

    /** Builds one program exposing several roots as result slots. */
    private Program buildCombinedProgram(List<DensityPlan.Node> roots) {
        final List<Step> steps = new ArrayList<>();
        final Map<DensityPlan.Node, Integer> slots = new IdentityHashMap<>();
        final int[] results = new int[roots.size()];
        for (int i = 0; i < results.length; i++) {
            results[i] = visit(roots.get(i), steps, slots);
        }
        final Program program = new Program(steps.toArray(new Step[0]), results);
        // Transient: prepareGrid may be called once per work unit. Only the
        // per-barrier child programs are cached and counted.
        return program;
    }

    /**
     * Adds {@code node}'s step and returns its slot. Scoped nodes become
     * barrier leaves; their filler subtree goes into a child program that is
     * shared by filler identity.
     */
    private int visit(DensityPlan.Node node, List<Step> steps,
                      Map<DensityPlan.Node, Integer> slots) {
        final Integer known = slots.get(node);
        if (known != null) {
            return known;
        }
        final DensityPlan.Op op = node.op();
        if (op == null) {
            throw new IllegalStateException("unplanned node " + node.source().getClass().getSimpleName());
        }
        final Scope scope = scopeOf(node);
        final int[] in;
        final Program child;
        if (scope != Scope.POINT) {
            // Barrier: the value comes from the child program, so the op's
            // input is not inlined here. Marker ops are Identity(filler).
            child = childProgram(op.inputs[0]);
            in = NO_INPUTS;
        } else {
            in = new int[op.inputs.length];
            for (int i = 0; i < in.length; i++) {
                in[i] = visit(op.inputs[i], steps, slots);
            }
            child = null;
        }
        final int out = steps.size();
        final Step step = new Step(node, op, scope, out, in, child);
        steps.add(step);
        if (scope == Scope.INTERPOLATED) {
            interpolatedSteps.add(step);
        }
        slots.put(node, out);
        return out;
    }

    private Program childProgram(DensityPlan.Node filler) {
        // Sharing by filler identity keeps duplicate marker wrappers from
        // duplicating the whole subtree.
        Program program = childPrograms.get(filler);
        if (program == null) {
            program = buildProgram(filler);
            childPrograms.put(filler, program);
        }
        return program;
    }

    private Scope scopeOf(DensityPlan.Node node) {
        final String marker = node.marker();
        if (marker == null) {
            return Scope.POINT;
        }
        return switch (marker) {
            case "Interpolated" -> interpolate ? Scope.INTERPOLATED : Scope.POINT;
            case "Cache2D", "FlatCache" -> Scope.COLUMN;
            case "CacheOnce" -> Scope.CELL;
            // CacheAllInCell is value-transparent per position in NoiseChunk
            // (it only batches the fill of the current cell), so it stays a
            // plain point step here.
            default -> Scope.POINT;
        };
    }

    private double evalProgram(Program program, int x, int y, int z, boolean useGrid) {
        return runProgram(program, x, y, z, useGrid)[program.results[0]];
    }

    private double[] runProgram(Program program, int x, int y, int z, boolean useGrid) {
        final double[] frame = program.frame;
        for (Step step : program.steps) {
            frame[step.out] = stepValue(step, frame, x, y, z, useGrid);
        }
        return frame;
    }

    private double stepValue(Step step, double[] frame, int x, int y, int z, boolean useGrid) {
        switch (step.scope) {
            case POINT:
                return evalPoint(step, frame, x, y, z);
            case COLUMN:
                if (step.valid && x == step.keyX && z == step.keyZ) {
                    return step.memo;
                }
                step.keyX = x;
                step.keyZ = z;
                step.valid = true;
                return step.memo = evalProgram(step.child, x, y, z, useGrid);
            case CELL: {
                final int cellX = Math.floorDiv(x, cellWidth);
                final int cellY = Math.floorDiv(y - minY, cellHeight);
                final int cellZ = Math.floorDiv(z, cellWidth);
                if (step.valid && cellX == step.keyX && cellY == step.keyY && cellZ == step.keyZ) {
                    return step.memo;
                }
                step.keyX = cellX;
                step.keyY = cellY;
                step.keyZ = cellZ;
                step.valid = true;
                return step.memo = evalProgram(step.child, x, y, z, useGrid);
            }
            case INTERPOLATED:
                return interpolated(step, x, y, z, useGrid);
            default:
                throw new IllegalStateException("unknown scope " + step.scope);
        }
    }

    private double evalPoint(Step step, double[] frame, int x, int y, int z) {
        if (step.op.kind == DensityPlan.OpKind.HOST) {
            return step.node.evalHost(x, y, z);
        }
        SlotReader reader = step.reader;
        if (reader == null) {
            reader = new SlotReader();
            reader.frame = frame;
            reader.in = step.in;
            step.reader = reader;
        }
        return DensityPlan.evalOp(step.op, x, y, z, reader);
    }

    /**
     * Same geometry and order as the plan's interpolated node: eight corners
     * around the cell, {@link Mth#lerp3} with (deltaX, deltaY, deltaZ).
     */
    private double interpolated(Step step, int x, int y, int z, boolean useGrid) {
        final CornerGrid grid = step.batchGrid;
        if (useGrid && grid != null) {
            final int gx = Math.floorDiv(x, cellWidth) - grid.baseX;
            final int gy = Math.floorDiv(y - minY, cellHeight) - grid.baseY;
            final int gz = Math.floorDiv(z, cellWidth) - grid.baseZ;
            if (gx >= 0 && gx + 1 < grid.sizeX && gy >= 0 && gy + 1 < grid.sizeY
                    && gz >= 0 && gz + 1 < grid.sizeZ) {
                final int x0 = (grid.baseX + gx) * cellWidth;
                final int y0 = minY + (grid.baseY + gy) * cellHeight;
                final int z0 = (grid.baseZ + gz) * cellWidth;
                final double fx = (x - x0) / (double) cellWidth;
                final double fy = (y - y0) / (double) cellHeight;
                final double fz = (z - z0) / (double) cellWidth;
                return Mth.lerp3(fx, fy, fz,
                        grid.at(gx, gy, gz), grid.at(gx + 1, gy, gz),
                        grid.at(gx, gy + 1, gz), grid.at(gx + 1, gy + 1, gz),
                        grid.at(gx, gy, gz + 1), grid.at(gx + 1, gy, gz + 1),
                        grid.at(gx, gy + 1, gz + 1), grid.at(gx + 1, gy + 1, gz + 1));
            }
        }
        final int x0 = Math.floorDiv(x, cellWidth) * cellWidth;
        final int z0 = Math.floorDiv(z, cellWidth) * cellWidth;
        final int y0 = Math.floorDiv(y - minY, cellHeight) * cellHeight + minY;
        final int cellX = Math.floorDiv(x, cellWidth);
        final int cellY = Math.floorDiv(y - minY, cellHeight);
        final int cellZ = Math.floorDiv(z, cellWidth);
        if (!step.valid || cellX != step.keyX || cellY != step.keyY || cellZ != step.keyZ) {
            final Program child = step.child;
            final double[] c = step.corners;
            final int x1 = x0 + cellWidth;
            final int y1 = y0 + cellHeight;
            final int z1 = z0 + cellWidth;
            c[0] = evalProgram(child, x0, y0, z0, useGrid);
            c[1] = evalProgram(child, x1, y0, z0, useGrid);
            c[2] = evalProgram(child, x0, y1, z0, useGrid);
            c[3] = evalProgram(child, x1, y1, z0, useGrid);
            c[4] = evalProgram(child, x0, y0, z1, useGrid);
            c[5] = evalProgram(child, x1, y0, z1, useGrid);
            c[6] = evalProgram(child, x0, y1, z1, useGrid);
            c[7] = evalProgram(child, x1, y1, z1, useGrid);
            step.keyX = cellX;
            step.keyY = cellY;
            step.keyZ = cellZ;
            step.valid = true;
        }
        final double fx = (x - x0) / (double) cellWidth;
        final double fy = (y - y0) / (double) cellHeight;
        final double fz = (z - z0) / (double) cellWidth;
        final double[] c = step.corners;
        return Mth.lerp3(fx, fy, fz, c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7]);
    }
}
