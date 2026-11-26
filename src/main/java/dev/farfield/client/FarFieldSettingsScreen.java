package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.PipelineOptions;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    private boolean render, capture, ssao, preferOit, seedPreview;
    private Map<String, Boolean> pipelineDraft = new LinkedHashMap<>();
    private Component status;
    private boolean statusFailed;
    private Button resetCacheButton;
    private Button importButton;

    public FarFieldSettingsScreen(Screen parent) {
        super(Component.translatable("farfield.settings.title"));
        this.parent = parent;
        draft(FarFieldClient.currentConfig());
        pipelineDraft = PipelineOptions.saved();
    }

    public static Screen openPipelineScreen(Screen parent) {
        return new StandalonePipelineScreen(parent, null);
    }

    public static Screen openPipelineScreen(Screen parent, Runnable onSaved) {
        return new StandalonePipelineScreen(parent, onSaved);
    }

    private void draft(FarFieldConfig config) {
        distance = config.distanceChunks(); nodes = config.maxResidentTiles(); memory = config.maxCpuMemoryMiB();
        visibleDistance = config.visibleDistanceChunks();
        sections = config.sectionsPerTick(); refresh = config.refreshSeconds();
        render = config.enabled(); capture = config.captureEnabled();
        ssao = config.ssaoEnabled(); ssaoStrength = config.ssaoStrength();
        preferOit = config.preferOit(); seedPreview = config.seedPreview();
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
                    if(before.seedPreview()!=after.seedPreview())seedPreview=after.seedPreview();
                })).bounds(x+halfWidth+gap,y+110,panelWidth-halfWidth-gap,20).build());
        // The browser and pipeline options are available from the Mods screen as well as in a world.
        addRenderableWidget(Button.builder(Component.translatable("farfield.cache.browser.title"),
                button -> minecraft.gui.setScreen(new CacheBrowserScreen(this)))
                .bounds(x, y + 132, halfWidth, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("farfield.pipeline.title"),
                button -> minecraft.gui.setScreen(new PipelineScreen(this, pipelineDraft, false)))
                .bounds(x + halfWidth + gap, y + 132, panelWidth - halfWidth - gap, 20)
                .tooltip(Tooltip.create(Component.translatable("farfield.pipeline.hint"))).build());
        resetCacheButton = addRenderableWidget(Button.builder(Component.translatable("farfield.settings.reset_cache"), button -> confirmCacheReset())
                .bounds(x, y + 154, halfWidth, 20)
                .tooltip(Tooltip.create(Component.translatable("farfield.settings.reset_cache_hint"))).build());
        resetCacheButton.active = FarFieldClient.canResetCache();
        importButton = addRenderableWidget(Button.builder(Component.translatable("farfield.import.title"),
                button -> minecraft.gui.setScreen(new ImportProgressScreen(this)))
                .bounds(x + halfWidth + gap, y + 154, panelWidth - halfWidth - gap, 20)
                .tooltip(Tooltip.create(Component.translatable("farfield.import.open_hint"))).build());
        importButton.active = minecraft.level != null;
        int actionWidth = (panelWidth - gap * 2) / 3;
        addRenderableWidget(Button.builder(Component.translatable("farfield.settings.defaults"), button -> {
            draft(FarFieldConfig.defaults());
            pipelineDraft = PipelineOptions.defaultsMap();
            rebuildWidgets();
        }).bounds(x, y + 176, actionWidth, 20)
                .tooltip(Tooltip.create(Component.translatable("farfield.settings.defaults_hint"))).build());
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
                    render, capture, ssao, ssaoStrength, gpuBudget, lodPixels, preferOit, visibleDistance, seedPreview));
            PipelineOptions.save(pipelineDraft);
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
        Component message = status != null ? status
                : (PipelineOptions.restartNeeded(pipelineDraft) ? Component.translatable("farfield.pipeline.restart_hint") : null);
        if (message != null) {
            var lines = font.split(message, Math.max(1, width - 20));
            int y = height - 12 - (lines.size() - 1) * 10;
            int color = status != null ? (statusFailed ? 0xffff6666 : 0xff88ff88) : 0xffffcc66;
            for (var line : lines) {
                graphics.centeredText(font, line, width / 2, y, color);
                y += 10;
            }
        }
    }

    @Override public void onClose() { minecraft.gui.setScreen(parent); }

    /** Shares the parent draft; Back does not apply or save settings. */
    private final class AppearanceScreen extends Screen {
        AppearanceScreen() { super(Component.translatable("farfield.settings.appearance")); }
        @Override protected void init() {
            int panel = Math.min(310, width - 20), gap = 6, half = (panel - gap) / 2;
            int x = (width - panel) / 2, y = Math.max(20, height / 2 - 95);
            var strength = new IntSlider(x, y + 48, panel, "ssao_strength", 0, 100, ssaoStrength, value -> ssaoStrength = value);
            strength.active = ssao;
            addRenderableWidget(Button.builder(toggle("ssao", ssao), button -> {
                ssao = !ssao; button.setMessage(toggle("ssao", ssao)); strength.active = ssao;
            }).bounds(x, y, panel, 20).tooltip(Tooltip.create(Component.translatable("farfield.sodium.ssao.tooltip"))).build());
            addRenderableWidget(Button.builder(toggle("prefer_oit", preferOit), button -> {
                preferOit = !preferOit; button.setMessage(toggle("prefer_oit", preferOit));
            }).bounds(x, y + 24, half, 20).tooltip(Tooltip.create(Component.translatable("farfield.sodium.prefer_oit.tooltip"))).build());
            addRenderableWidget(Button.builder(toggle("seed_preview", seedPreview), button -> {
                seedPreview = !seedPreview; button.setMessage(toggle("seed_preview", seedPreview));
            }).bounds(x + half + gap, y + 24, panel - half - gap, 20)
                    .tooltip(Tooltip.create(Component.translatable("farfield.sodium.seed_preview.tooltip"))).build());
            addRenderableWidget(strength);
            addRenderableWidget(new IntSlider(x, y + 72, panel, "gpu_budget", 8, FarFieldConfig.MAX_GPU_MEMORY_MIB, gpuBudget, value -> gpuBudget = value));
            addRenderableWidget(new IntSlider(x, y + 96, panel, "lod_pixels", 8, 512, lodPixels, value -> lodPixels = value));
            addPipelineToggle(x, y + 120, half, "farfield.packMeshShader");
            addPipelineToggle(x + half + gap, y + 120, panel - half - gap, "farfield.packMeshletTable");
            addPipelineToggle(x, y + 142, half, "farfield.packVisibilityBuffer");
            addPipelineToggle(x + half + gap, y + 142, panel - half - gap, "farfield.packComputeRaster");
            var def = FarFieldConfig.defaults();
            addRenderableWidget(Button.builder(Component.translatable("farfield.settings.defaults"), button -> {
                ssao = def.ssaoEnabled();
                preferOit = def.preferOit();
                seedPreview = def.seedPreview();
                ssaoStrength = def.ssaoStrength();
                gpuBudget = def.gpuBudgetMiB();
                lodPixels = def.lodPixels();
                var pipeDef = PipelineOptions.defaultsMap();
                Boolean packDef = pipeDef.get("farfield.packMeshShader");
                if (packDef != null) pipelineDraft.put("farfield.packMeshShader", packDef);
                for (String key : PipelineOptions.PACK_MESH_SUB_OPTIONS) {
                    Boolean val = pipeDef.get(key);
                    if (val != null) pipelineDraft.put(key, val);
                }
                rebuildWidgets();
            }).bounds(x, y + 166, half, 20)
                    .tooltip(Tooltip.create(Component.translatable("farfield.settings.defaults_hint"))).build());
            addRenderableWidget(Button.builder(Component.translatable("gui.back"), button -> onClose())
                    .bounds(x + half + gap, y + 166, panel - half - gap, 20).build());
        }

        private void addPipelineToggle(int bx, int by, int bw, String property) {
            var opt = PipelineOptions.OPTIONS.stream().filter(o -> o.property().equals(property)).findFirst().orElse(null);
            if (opt == null) return;
            boolean locked = PipelineOptions.fixedByJvm(opt);
            var btn = Button.builder(PipelineScreen.optionLabel(opt, pipelineDraft), button -> {
                boolean next = !pipelineDraft.getOrDefault(opt.property(), opt.defaultValue());
                pipelineDraft.put(opt.property(), next);
                if (opt.property().equals("farfield.packMeshShader") && next) {
                    PipelineOptions.syncPackMeshEnable(
                            Map.of("farfield.packMeshShader", false),
                            pipelineDraft,
                            java.util.Set.of("farfield.packMeshShader"));
                    rebuildWidgets();
                    return;
                }
                button.setMessage(PipelineScreen.optionLabel(opt, pipelineDraft));
            }).bounds(bx, by, bw, 20).tooltip(Tooltip.create(PipelineScreen.optionTooltip(opt, locked))).build();
            btn.active = !locked;
            addRenderableWidget(btn);
        }

        @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            graphics.centeredText(font, title, width / 2, 15, 0xffffffff);
        }
        @Override public void onClose() { minecraft.gui.setScreen(FarFieldSettingsScreen.this); }
    }

    private static final class StandalonePipelineScreen extends PipelineScreen {
        StandalonePipelineScreen(Screen parent, Runnable onSaved) {
            super(parent, PipelineOptions.saved(), true, onSaved);
        }
    }

    /** Categorized pipeline & optional parameter switches, with one-click fast preset and defaults. */
    private static class PipelineScreen extends Screen {
        private static final List<String> GROUPS = List.of("client", "appearance", "server");
        private final Screen returnScreen;
        private final Map<String, Boolean> draft;
        private final boolean saveOnClose;
        private final Runnable onSaved;
        private String currentGroup = "client";
        private Component errorStatus;

        PipelineScreen(Screen returnScreen, Map<String, Boolean> draft, boolean saveOnClose) {
            this(returnScreen, draft, saveOnClose, null);
        }

        PipelineScreen(Screen returnScreen, Map<String, Boolean> draft, boolean saveOnClose, Runnable onSaved) {
            super(Component.translatable("farfield.pipeline.title"));
            this.returnScreen = returnScreen;
            this.draft = draft;
            this.saveOnClose = saveOnClose;
            this.onSaved = onSaved;
        }

        @Override protected void init() {
            int panel = Math.min(316, width - 16), gap = 6;
            var groupOptions = PipelineOptions.OPTIONS.stream().filter(o -> o.group().equals(currentGroup)).toList();
            int rows = Math.max(4, (groupOptions.size() + 1) >> 1);
            int totalH = 26 + rows * 22 + 8 + 44;
            int x = (width - panel) / 2, y = Math.max(22, (height - totalH) / 2);
            int tabW = (panel - gap * 2) / 3;
            for (int i = 0; i < GROUPS.size(); i++) {
                String g = GROUPS.get(i);
                int tx = x + i * (tabW + gap);
                int tw = i == GROUPS.size() - 1 ? panel - i * (tabW + gap) : tabW;
                var tab = Button.builder(Component.translatable("farfield.pipeline.group." + g), b -> {
                    currentGroup = g; rebuildWidgets();
                }).bounds(tx, y, tw, 20).build();
                tab.active = !g.equals(currentGroup);
                addRenderableWidget(tab);
            }

            int half = (panel - gap) / 2;
            int startY = y + 26;
            for (int i = 0; i < groupOptions.size(); i++) {
                var opt = groupOptions.get(i);
                int col = i & 1, row = i >> 1;
                int bx = col == 0 ? x : x + half + gap;
                int bw = col == 0 ? half : panel - half - gap;
                int by = startY + row * 22;
                boolean locked = PipelineOptions.fixedByJvm(opt);
                var btn = Button.builder(optionLabel(opt), b -> {
                    boolean next = !draft.getOrDefault(opt.property(), opt.defaultValue());
                    draft.put(opt.property(), next);
                    if (opt.property().equals("farfield.packMeshShader") && next
                            && PipelineOptions.syncPackMeshEnable(
                                    Map.of("farfield.packMeshShader", false),
                                    draft,
                                    java.util.Set.of("farfield.packMeshShader"))) {
                        rebuildWidgets();
                        return;
                    }
                    b.setMessage(optionLabel(opt));
                }).bounds(bx, by, bw, 20).tooltip(Tooltip.create(optionTooltip(opt, locked))).build();
                btn.active = !locked;
                addRenderableWidget(btn);
            }

            int bottomY = startY + rows * 22 + 8;
            addRenderableWidget(Button.builder(Component.translatable("farfield.pipeline.preset_fast"), b -> {
                draft.putAll(PipelineOptions.recommendedMap());
                rebuildWidgets();
            }).bounds(x, bottomY, half, 20)
                    .tooltip(Tooltip.create(Component.translatable("farfield.pipeline.preset_fast.hint"))).build());
            addRenderableWidget(Button.builder(Component.translatable("farfield.pipeline.preset_legacy"), b -> {
                draft.putAll(PipelineOptions.legacyMap());
                rebuildWidgets();
            }).bounds(x + half + gap, bottomY, panel - half - gap, 20)
                    .tooltip(Tooltip.create(Component.translatable("farfield.pipeline.preset_legacy.hint"))).build());

            if (saveOnClose) {
                addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), b -> minecraft.gui.setScreen(returnScreen))
                        .bounds(x, bottomY + 24, half, 20).build());
                addRenderableWidget(Button.builder(Component.translatable("farfield.settings.save"), b -> onClose())
                        .bounds(x + half + gap, bottomY + 24, panel - half - gap, 20).build());
            } else {
                addRenderableWidget(Button.builder(Component.translatable("gui.back"), b -> onClose())
                        .bounds(x, bottomY + 24, panel, 20).build());
            }
        }

        private Component optionLabel(PipelineOptions.Option opt) {
            return optionLabel(opt, draft);
        }

        static Component optionLabel(PipelineOptions.Option opt, Map<String, Boolean> draft) {
            boolean val = draft.getOrDefault(opt.property(), opt.defaultValue());
            var state = Component.translatable(val ? "options.on" : "options.off");
            if (PipelineOptions.fixedByJvm(opt)) {
                return Component.translatable("farfield.pipeline.entry_jvm", Component.translatable(opt.langKey()), state);
            }
            return Component.translatable("farfield.pipeline.entry", Component.translatable(opt.langKey()), state);
        }

        static Component optionTooltip(PipelineOptions.Option opt, boolean locked) {
            var defState = Component.translatable(opt.defaultValue() ? "options.on" : "options.off");
            var recState = Component.translatable(opt.recommended() ? "options.on" : "options.off");
            var base = Component.translatable("farfield.pipeline.tooltip_format",
                    Component.translatable(opt.tooltipKey()), opt.property(), defState, recState);
            if (!locked) return base;
            return Component.translatable("farfield.pipeline.tooltip_locked", base);
        }

        @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            graphics.centeredText(font, title, width / 2, 10, 0xffffffff);
            Component msg = errorStatus != null ? errorStatus
                    : (PipelineOptions.restartNeeded(draft) ? Component.translatable("farfield.pipeline.restart_hint") : null);
            if (msg != null) {
                var lines = font.split(msg, Math.max(1, width - 20));
                int y = height - 12 - (lines.size() - 1) * 10;
                int color = errorStatus != null ? 0xffff6666 : 0xffffcc66;
                for (var line : lines) {
                    graphics.centeredText(font, line, width / 2, y, color);
                    y += 10;
                }
            }
        }

        @Override public void onClose() {
            if (saveOnClose) {
                try {
                    PipelineOptions.save(draft);
                    if (onSaved != null) onSaved.run();
                } catch (IOException ex) {
                    FarField.LOGGER.warn("Cannot save FarField pipeline options", ex);
                    errorStatus = Component.translatable("farfield.settings.save_failed");
                    return;
                }
            }
            minecraft.gui.setScreen(returnScreen);
        }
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
