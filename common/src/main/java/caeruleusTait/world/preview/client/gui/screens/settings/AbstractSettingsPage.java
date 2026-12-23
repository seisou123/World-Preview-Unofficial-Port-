package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.domain.ui.ConfigurablePage;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/**
 * Bridge between the domain {@link ConfigurablePage} and the Minecraft-specific
 * {@link SettingsPage} interface.
 *
 * <p>Provides shared widget-creation helpers (checkbox rows, slider rows, labels)
 * that were previously duplicated across all six settings page implementations.
 * Subclasses extend this class and call the helper methods from their
 * {@link #build(ScreenRectangle, PreviewContainer)} implementation.
 *
 * <p>Domain-level reset is bridged automatically:
 * <ul>
 *   <li>{@link #reset()} delegates to {@link ConfigurablePage#resetDefaults()}</li>
 * </ul>
 */
public abstract class AbstractSettingsPage extends ConfigurablePage implements SettingsPage {

    protected final List<AbstractWidget> widgets = new ArrayList<>();

    protected AbstractSettingsPage(String title, PageCategory category) {
        super(title, category);
    }

    // ---- SettingsPage implementation ----

    @Override
    public List<AbstractWidget> widgets() {
        return widgets;
    }

    @Override
    public void save() {
        // Values are already applied via callbacks by default.
        // Subclasses can override for explicit save logic.
    }

    @Override
    public void reset() {
        resetDefaults();
    }

    // ---- Shared widget creation helpers ----

    private static final int FORM_GAP = 10;
    private static final int STACKED_LABEL_SPACE = 18;
    private static final int MIN_INLINE_CONTROL_WIDTH = 70;

    /** Adds a section heading and returns the top of its first control. */
    protected int addSection(int x, int y, ScreenRectangle area, Component title) {
        int headingY = y + 6;
        widgets.add(new StringWidget(x, headingY, contentWidth(area, x), 14,
                title.copy().withStyle(style -> style.withColor(SettingsTheme.PRIMARY_LIGHT & 0xFFFFFF)),
                Minecraft.getInstance().font));
        return headingY + 17;
    }

    private boolean stackedForm(ScreenRectangle area, int x) {
        return contentWidth(area, x) < SettingsTheme.LABEL_WIDTH + FORM_GAP + MIN_INLINE_CONTROL_WIDTH;
    }

    protected int formLabelWidth(ScreenRectangle area, int x) {
        return stackedForm(area, x) ? contentWidth(area, x) : SettingsTheme.LABEL_WIDTH;
    }

    protected int formLabelHeight(ScreenRectangle area, int x) {
        return stackedForm(area, x) ? STACKED_LABEL_SPACE : SettingsTheme.ROW_HEIGHT;
    }

    protected int formControlX(ScreenRectangle area, int x) {
        return stackedForm(area, x) ? x : x + SettingsTheme.LABEL_WIDTH + FORM_GAP;
    }

    protected int formControlY(ScreenRectangle area, int x, int y) {
        return stackedForm(area, x) ? y + STACKED_LABEL_SPACE : y;
    }

    protected int formRowHeight(ScreenRectangle area, int x) {
        return formControlY(area, x, 0) + SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
    }

    /**
     * Adds a checkbox row at the given position.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     * @param area the content area used to fit the label
     * @param label the checkbox label
     * @param value the initial checked state
     * @param onSave callback invoked when the checkbox state changes
     * @return the y coordinate (unchanged; caller advances y manually)
     */
    protected int addCheckboxRow(int x, int y, ScreenRectangle area, Component label, boolean value,
                                 Consumer<Boolean> onSave) {
        return addCheckboxRow(x, y, area, label, value, null, onSave);
    }

    /**
     * Adds a checkbox row with an optional tooltip.
     */
    protected int addCheckboxRow(int x, int y, ScreenRectangle area, Component label, boolean value,
                                 Component tooltip, Consumer<Boolean> onSave) {
        addCheckboxRowWidget(x, y, area, label, value, tooltip, onSave);
        return y;
    }

    /**
     * Adds a checkbox row and returns the widget, for pages that need to
     * enable/disable it from another control. The plain overload above stays
     * as the returning-y form used by every existing call site.
     */
    protected Checkbox addCheckboxRowWidget(int x, int y, ScreenRectangle area, Component label, boolean value,
                                            Component tooltip, Consumer<Boolean> onSave) {
        final Checkbox cb = createCheckbox(x, y, area, label, value, tooltip, onSave);
        widgets.add(cb);
        return cb;
    }

    /**
     * Adds a slider row and returns the widget; see
     * {@link #addCheckboxRowWidget}. Same layout as {@link #addSliderRow}.
     */
    protected AbstractSliderButton addSliderRowWidget(int x, int y, ScreenRectangle area,
                                                      Component label, int value, int min, int max,
                                                      Component tooltip, IntConsumer onSave) {
        final AbstractSliderButton slider = createSlider(x, y, area, label, value, min, max, tooltip, onSave);
        widgets.add(slider);
        return slider;
    }

    /**
     * Same as above, but the slider's message is built by
     * {@code messageFactory} instead of printing the raw number, for
     * enumerated settings such as quality tiers.
     */
    protected AbstractSliderButton addSliderRowWidget(int x, int y, ScreenRectangle area,
                                                      Component label, int value, int min, int max,
                                                      Component tooltip, IntConsumer onSave,
                                                      IntFunction<Component> messageFactory) {
        final AbstractSliderButton slider = createSlider(x, y, area, label, value, min, max, tooltip, onSave,
                messageFactory);
        widgets.add(slider);
        return slider;
    }

    private Checkbox createCheckbox(int x, int y, ScreenRectangle area, Component label, boolean value,
                                    Component tooltip, Consumer<Boolean> onSave) {
        var font = Minecraft.getInstance().font;
        int maxLabelWidth = Math.max(0, contentWidth(area, x) - 24);
        if (font.width(label) > maxLabelWidth) {
            tooltip = tooltip == null ? label : label.copy().append("\n\n").append(tooltip);
            String ellipsis = "…";
            String clipped = font.plainSubstrByWidth(label.getString(), Math.max(0, maxLabelWidth - font.width(ellipsis)));
            label = Component.literal(clipped + ellipsis);
        }
        Checkbox cb = Checkbox.builder(label, font)
                .selected(value)
                .onValueChange((box, val) -> onSave.accept(val))
                .build();
        if (tooltip != null) {
            cb.setTooltip(Tooltip.create(tooltip));
        }
        cb.setPosition(x, y);
        return cb;
    }

    private AbstractSliderButton createSlider(int x, int y, ScreenRectangle area,
                                              Component label, int value, int min, int max,
                                              Component tooltip, IntConsumer onSave) {
        return createSlider(x, y, area, label, value, min, max, tooltip, onSave,
                v -> Component.literal(String.valueOf(v)));
    }

    private AbstractSliderButton createSlider(int x, int y, ScreenRectangle area,
                                              Component label, int value, int min, int max,
                                              Component tooltip, IntConsumer onSave,
                                              IntFunction<Component> messageFactory) {
        widgets.add(new StringWidget(x, y, formLabelWidth(area, x), formLabelHeight(area, x),
                label, Minecraft.getInstance().font));

        int sliderX = formControlX(area, x);
        int sliderY = formControlY(area, x, y);
        int range = Math.max(0, max - min);
        int clampedValue = Math.max(min, Math.min(max, value));
        AbstractSliderButton slider = new AbstractSliderButton(sliderX, sliderY, controlWidth(area, sliderX), 20,
                messageFactory.apply(clampedValue),
                range == 0 ? 0.0 : (double) (clampedValue - min) / range) {
            @Override
            protected void updateMessage() {
                int v = range == 0 ? min : (int) Math.round(value * range + min);
                this.setMessage(messageFactory.apply(v));
            }

            @Override
            protected void applyValue() {
                int v = range == 0 ? min : (int) Math.round(this.value * range + min);
                onSave.accept(Math.max(min, Math.min(max, v)));
            }
        };
        if (tooltip != null) {
            slider.setTooltip(Tooltip.create(tooltip));
        }
        return slider;
    }

    /**
     * Adds a slider row with a label and tooltip.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     * @param area the content area for width calculation
     * @param label the slider label
     * @param value the initial value
     * @param min the minimum value
     * @param max the maximum value
     * @param tooltip optional tooltip (may be null)
     * @param onSave callback invoked when the slider value changes
     * @return the y coordinate (unchanged; caller advances y manually)
     */
    protected int addSliderRow(int x, int y, ScreenRectangle area,
                               Component label, int value, int min, int max,
                               Component tooltip, IntConsumer onSave) {
        addSliderRowWidget(x, y, area, label, value, min, max, tooltip, onSave);
        return y;
    }

    /** Calculates the available content width for a full-width widget. */
    protected int contentWidth(ScreenRectangle area, int x) {
        return Math.max(20, area.right() - x - SettingsTheme.CONTENT_PADDING);
    }

    /** Calculates the width for a standard control widget. */
    protected int controlWidth(ScreenRectangle area, int x) {
        return Math.max(20, Math.min(SettingsTheme.CONTROL_WIDTH,
                area.right() - x - SettingsTheme.CONTENT_PADDING));
    }
}
