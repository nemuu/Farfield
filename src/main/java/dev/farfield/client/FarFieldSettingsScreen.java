package dev.farfield.client;

import dev.farfield.FarField;
import java.io.IOException;
import java.util.function.IntConsumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Draft changes only take effect after Save; works both in-world and from the Mods screen. */
public final class FarFieldSettingsScreen extends Screen {
    private final Screen parent;
    private int distance, visibleDistance, nodes, memory, sections, refresh, ssaoStrength, gpuBudget, lodPixels;
    private boolean render, capture, ssao, preferOit;
    private Component status;
    private boolean statusFailed;
    private Button resetCacheButton;
    private Button importButton;

    public FarFieldSettingsScreen(Screen parent) {
        super(Component.translatable("farfield.settings.title"));
        this.parent = parent;
        draft(FarFieldClient.currentConfig());
    }

    private void draft(FarFieldConfig config) {
        distance = config.distanceChunks(); nodes = config.maxResidentTiles(); memory = config.maxCpuMemoryMiB();
        visibleDistance = config.visibleDistanceChunks();
        sections = config.sectionsPerTick(); refresh = config.refreshSeconds();
        render = config.enabled(); capture = config.captureEnabled();
        ssao = config.ssaoEnabled(); ssaoStrength = config.ssaoStrength();
        preferOit=config.preferOit();
        gpuBudget = config.gpuBudgetMiB(); lodPixels = config.lodPixels();
    }

    @Override protected void init() {
        // Compact rows leave room for feedback at the minimum 320 x 240 GUI size.
        int panelWidth = Math.min(310, width - 20), gap = 6;
        int x = (width - panelWidth) / 2, y = Math.max(20, (height - 216) / 2);
        int halfWidth = (panelWidth - gap) / 2;
        addRenderableWidget(Button.builder(toggle("render", render), button -> {
            render = !render; button.setMessage(toggle("render", render));
        }).bounds(x, y, halfWidth, 20).build());
        addRenderableWidget(Button.builder(toggle("capture", capture), button -> {
            capture = !capture; button.setMessage(toggle("capture", capture));
        }).bounds(x + halfWidth + gap, y, panelWidth - halfWidth - gap, 20).build());
        var distanceSlider=new IntSlider(x, y + 22, halfWidth, "distance", FarFieldConfig.MIN_DISTANCE_CHUNKS,
                FarFieldConfig.MAX_DISTANCE_CHUNKS, distance, value -> distance = value);
        distanceSlider.setTooltip(Tooltip.create(Component.translatable("farfield.sodium.distance.tooltip")));
        addRenderableWidget(distanceSlider);
        var visibleSlider=new IntSlider(x+halfWidth+gap,y+22,panelWidth-halfWidth-gap,"visible_distance",
                FarFieldConfig.MIN_DISTANCE_CHUNKS,FarFieldConfig.MAX_DISTANCE_CHUNKS,visibleDistance,value->visibleDistance=value);
        visibleSlider.setTooltip(Tooltip.create(Component.translatable("farfield.sodium.visible_distance.tooltip")));
        addRenderableWidget(visibleSlider);
        var nodesSlider=new IntSlider(x,y+44,panelWidth,"nodes",0,FarFieldConfig.MAX_RESIDENT_TILES,nodes,value->nodes=value);
        nodesSlider.setTooltip(Tooltip.create(Component.translatable("farfield.sodium.nodes.tooltip")));addRenderableWidget(nodesSlider);
        var memorySlider=new IntSlider(x,y+66,panelWidth,"memory",32,FarFieldConfig.MAX_CPU_MEMORY_MIB,memory,value->memory=value);
        memorySlider.setTooltip(Tooltip.create(Component.translatable("farfield.sodium.memory.tooltip")));addRenderableWidget(memorySlider);
        addRenderableWidget(new IntSlider(x, y + 88, halfWidth, "sections", 4, 16, sections, value -> sections = value));
        addRenderableWidget(new IntSlider(x + halfWidth + gap, y + 88, panelWidth - halfWidth - gap, "refresh", 5, 600, refresh, value -> refresh = value));
        addRenderableWidget(Button.builder(Component.translatable("farfield.settings.appearance"),
                button -> minecraft.gui.setScreen(new AppearanceScreen())).bounds(x, y + 110, halfWidth, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("farfield.monitor.title"),
                button -> dev.farfield.client.monitor.MonitorUi.open(this,(before,after)->{
                    if(before.distanceChunks()!=after.distanceChunks())distance=after.distanceChunks();
                    if(before.visibleDistanceChunks()!=after.visibleDistanceChunks())visibleDistance=after.visibleDistanceChunks();
                    if(before.maxCpuMemoryMiB()!=after.maxCpuMemoryMiB())memory=after.maxCpuMemoryMiB();
                    if(before.maxResidentTiles()!=after.maxResidentTiles())nodes=after.maxResidentTiles();
                    if(before.gpuBudgetMiB()!=after.gpuBudgetMiB())gpuBudget=after.gpuBudgetMiB();
                    if(before.lodPixels()!=after.lodPixels())lodPixels=after.lodPixels();
                })).bounds(x+halfWidth+gap,y+110,halfWidth,20).build());
        resetCacheButton = addRenderableWidget(Button.builder(Component.translatable("farfield.settings.reset_cache"), button -> confirmCacheReset())
                .bounds(x, y + 154, halfWidth, 20)
                .tooltip(Tooltip.create(Component.translatable("farfield.settings.reset_cache_hint"))).build());
        resetCacheButton.active = FarFieldClient.canResetCache();
        importButton = addRenderableWidget(Button.builder(Component.translatable("farfield.import.title"),
                button -> minecraft.gui.setScreen(new ImportProgressScreen(this)))
                .bounds(x + halfWidth + gap, y + 154, panelWidth - halfWidth - gap, 20)
                .tooltip(Tooltip.create(Component.translatable("farfield.import.open_hint"))).build());
        importButton.active = minecraft.level != null;
        // The browser is available from the Mods screen as well as in a world.
        addRenderableWidget(Button.builder(Component.translatable("farfield.cache.browser.title"),
                button -> minecraft.gui.setScreen(new CacheBrowserScreen(this)))
                .bounds(x,y+132,panelWidth,20).build());
        int actionWidth = (panelWidth - gap * 2) / 3;
        addRenderableWidget(Button.builder(Component.translatable("farfield.settings.defaults"), button -> {
            draft(FarFieldConfig.defaults()); rebuildWidgets();
        }).bounds(x, y + 176, actionWidth, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), button -> onClose())
                .bounds(x + actionWidth + gap, y + 176, actionWidth, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("farfield.settings.save"), button -> save())
                .bounds(x + (actionWidth + gap) * 2, y + 176, panelWidth - (actionWidth + gap) * 2, 20).build());
    }

    private static Component toggle(String key, boolean value) {
        return Component.translatable("farfield.settings." + key, Component.translatable(value ? "options.on" : "options.off"));
    }

    private void save() {
        try {
            FarFieldClient.applyConfig(new FarFieldConfig(distance, nodes, memory, sections, refresh,
                    render, capture, ssao, ssaoStrength, gpuBudget, lodPixels,preferOit,visibleDistance,FarFieldClient.currentConfig().seedPreview()));
            onClose();
        } catch (IOException ex) {
            FarField.LOGGER.warn("Cannot save FarField settings", ex);
            status = Component.translatable("farfield.settings.save_failed");
            statusFailed = true;
        }
    }

    private void confirmCacheReset() {
        CacheResetUi.confirm(this, (message, failed) -> {
            status = message;
            statusFailed = failed;
        });
    }

    @Override public void tick() {
        super.tick();
        if (resetCacheButton != null) resetCacheButton.active = FarFieldClient.canResetCache();
        if (importButton != null) importButton.active = minecraft.level != null;
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.centeredText(font, title, width / 2, 10, 0xffffffff);
        if (status != null) {
            var lines = font.split(status, Math.max(1, width - 20));
            int y = height - 12 - (lines.size() - 1) * 10;
            for (var line : lines) {
                graphics.centeredText(font, line, width / 2, y, statusFailed ? 0xffff6666 : 0xff88ff88);
                y += 10;
            }
        }
    }

    @Override public void onClose() { minecraft.gui.setScreen(parent); }

    /** Shares the parent draft; Back does not apply or save settings. */
    private final class AppearanceScreen extends Screen {
        AppearanceScreen() { super(Component.translatable("farfield.settings.appearance")); }
        @Override protected void init() {
            int panel = Math.min(310, width - 20), x = (width - panel) / 2, y = Math.max(24, height / 2 - 72);
            var strength = new IntSlider(x, y + 48, panel, "ssao_strength", 0, 100, ssaoStrength, value -> ssaoStrength = value);
            strength.active = ssao;
            addRenderableWidget(Button.builder(toggle("ssao", ssao), button -> {
                ssao = !ssao; button.setMessage(toggle("ssao", ssao)); strength.active = ssao;
            }).bounds(x, y, panel, 20).tooltip(Tooltip.create(Component.translatable("farfield.sodium.ssao.tooltip"))).build());
            addRenderableWidget(Button.builder(toggle("prefer_oit",preferOit),button->{
                preferOit=!preferOit;button.setMessage(toggle("prefer_oit",preferOit));
            }).bounds(x,y+24,panel,20).tooltip(Tooltip.create(Component.translatable("farfield.sodium.prefer_oit.tooltip"))).build());
            addRenderableWidget(strength);
            addRenderableWidget(new IntSlider(x,y+72,panel,"gpu_budget",8,FarFieldConfig.MAX_GPU_MEMORY_MIB,gpuBudget,value -> gpuBudget=value));
            addRenderableWidget(new IntSlider(x,y+96,panel,"lod_pixels",8,512,lodPixels,value -> lodPixels=value));
            addRenderableWidget(Button.builder(Component.translatable("gui.back"), button -> onClose())
                    .bounds(x, y + 122, panel, 20).build());
        }
        @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            graphics.centeredText(font, title, width / 2, 15, 0xffffffff);
        }
        @Override public void onClose() { minecraft.gui.setScreen(FarFieldSettingsScreen.this); }
    }

    private static final class IntSlider extends AbstractSliderButton {
        private final String key;
        private final int min, max;
        private final IntConsumer changed;

        IntSlider(int x, int y, int width, String key, int min, int max, int initial, IntConsumer changed) {
            super(x, y, width, 20, Component.empty(), (initial - min) / (double) (max - min));
            this.key = key; this.min = min; this.max = max; this.changed = changed;
            updateMessage();
        }
        private int number() { int n=Math.clamp(min + (int) Math.round(value * (max - min)), min, max);return key.equals("nodes")&&n>0?Math.max(64,n):n; }
        @Override protected void updateMessage() { setMessage(key.equals("nodes")&&number()==0?Component.translatable("farfield.settings.nodes.auto")
                :Component.translatable("farfield.settings." + key, number())); }
        @Override protected void applyValue() { changed.accept(number()); }
    }
}
