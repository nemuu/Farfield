package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.PipelineOptions;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPointForge;
import net.caffeinemc.mods.sodium.api.config.ConfigState;
import net.caffeinemc.mods.sodium.api.config.StorageEventHandler;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.BooleanOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.IntegerOptionBuilder;
import net.caffeinemc.mods.sodium.client.config.ConfigManager;
import net.caffeinemc.mods.sodium.client.config.structure.OptionPage;
import net.caffeinemc.mods.sodium.client.config.structure.StatefulOption;
import net.caffeinemc.mods.sodium.client.gui.VideoSettingsScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/** Native Sodium 0.9.2 options. The Forge annotation is discovered by Sodium's config loader. */
@ConfigEntryPointForge(FarField.MOD_ID)
public final class SodiumSettingsIntegration implements ConfigEntryPoint {
    private static FailedSave pendingFailure;
    private record FailedSave(Screen parent, FarFieldConfig draft) {}

    public static Identifier optionId(String name) { return Identifier.fromNamespaceAndPath(FarField.MOD_ID, name); }

    @Override public void registerConfigLate(ConfigBuilder builder) {
        var storage = new SettingsStorage();
        var defaults = FarFieldConfig.defaults();
        var page = builder.createOptionPage().setName(Component.translatable("farfield.settings.title"));
        var display = builder.createOptionGroup().setName(text("display_group"));
        display.addOption(bool(builder, storage, "render", FarFieldConfig::enabled, defaults.enabled()));
        display.addOption(bool(builder, storage, "capture", FarFieldConfig::captureEnabled, defaults.captureEnabled()));
        display.addOption(integer(builder, storage, "distance", FarFieldConfig::distanceChunks, defaults.distanceChunks(),
                FarFieldConfig.MIN_DISTANCE_CHUNKS, FarFieldConfig.MAX_DISTANCE_CHUNKS));
        display.addOption(integer(builder, storage, "visible_distance", FarFieldConfig::visibleDistanceChunks, defaults.visibleDistanceChunks(),
                FarFieldConfig.MIN_DISTANCE_CHUNKS, FarFieldConfig.MAX_DISTANCE_CHUNKS));
        display.addOption(integer(builder, storage, "nodes", FarFieldConfig::maxResidentTiles, defaults.maxResidentTiles(), 0, FarFieldConfig.MAX_RESIDENT_TILES));
        display.addOption(integer(builder, storage, "memory", FarFieldConfig::maxCpuMemoryMiB, defaults.maxCpuMemoryMiB(), 32, FarFieldConfig.MAX_CPU_MEMORY_MIB));
        page.addOptionGroup(display);
        var capture = builder.createOptionGroup().setName(text("capture_group"));
        capture.addOption(integer(builder, storage, "sections", FarFieldConfig::sectionsPerTick, defaults.sectionsPerTick(), 4, 16)
                .setEnabledProvider(state -> state.readBooleanOption(optionId("capture")), optionId("capture"))
                .setControlHiddenWhenDisabled(false));
        capture.addOption(integer(builder, storage, "refresh", FarFieldConfig::refreshSeconds, defaults.refreshSeconds(), 5, 600)
                .setEnabledProvider(state -> state.readBooleanOption(optionId("capture")), optionId("capture"))
                .setControlHiddenWhenDisabled(false));
        page.addOptionGroup(capture);
        var appearance = builder.createOptionGroup().setName(text("appearance_group"));
        appearance.addOption(bool(builder, storage, "ssao", FarFieldConfig::ssaoEnabled, defaults.ssaoEnabled()));
        appearance.addOption(bool(builder, storage, "prefer_oit", FarFieldConfig::preferOit, defaults.preferOit()));
        appearance.addOption(bool(builder, storage, "seed_preview", FarFieldConfig::seedPreview, defaults.seedPreview()));
        appearance.addOption(integer(builder, storage, "ssao_strength", FarFieldConfig::ssaoStrength, defaults.ssaoStrength(), 0, 100)
                .setEnabledProvider(state -> state.readBooleanOption(optionId("ssao")), optionId("ssao"))
                .setControlHiddenWhenDisabled(false));
        appearance.addOption(integer(builder, storage, "gpu_budget", FarFieldConfig::gpuBudgetMiB,
                defaults.gpuBudgetMiB(), 8, FarFieldConfig.MAX_GPU_MEMORY_MIB));
        appearance.addOption(integer(builder, storage, "lod_pixels", FarFieldConfig::lodPixels,
                defaults.lodPixels(), 8, 512));
        page.addOptionGroup(appearance);
        var pipeline = builder.createOptionGroup().setName(text("pipeline_group"));
        pipeline.addOption(builder.createExternalButtonOption(optionId("pipeline_preset_fast"))
                .setName(Component.translatable("farfield.pipeline.preset_fast"))
                .setTooltip(Component.translatable("farfield.pipeline.preset_fast.hint"))
                .setScreenConsumer(parent -> {
                    applyPipelinePresetInSodium(PipelineOptions.recommendedMap());
                    Minecraft.getInstance().gui.setScreen(parent);
                }));
        pipeline.addOption(builder.createExternalButtonOption(optionId("pipeline_preset_legacy"))
                .setName(Component.translatable("farfield.pipeline.preset_legacy"))
                .setTooltip(Component.translatable("farfield.pipeline.preset_legacy.hint"))
                .setScreenConsumer(parent -> {
                    applyPipelinePresetInSodium(PipelineOptions.legacyMap());
                    Minecraft.getInstance().gui.setScreen(parent);
                }));
        for (var opt : PipelineOptions.OPTIONS) {
            String key = opt.sodiumKey();
            var defState = Component.translatable(opt.defaultValue() ? "options.on" : "options.off");
            var recState = Component.translatable(opt.recommended() ? "options.on" : "options.off");
            var tip = Component.translatable("farfield.pipeline.tooltip_format",
                    Component.translatable(opt.tooltipKey()), opt.property(), defState, recState);
            pipeline.addOption(builder.createBooleanOption(optionId(key))
                    .setName(Component.translatable(opt.langKey()))
                    .setTooltip(PipelineOptions.fixedByJvm(opt) ? Component.translatable("farfield.pipeline.tooltip_locked", tip) : tip)
                    .setDefaultValue(opt.defaultValue())
                    .setEnabledProvider(state -> !PipelineOptions.fixedByJvm(opt), ConfigState.UPDATE_ON_REBUILD)
                    .setControlHiddenWhenDisabled(false)
                    .setStorageHandler(storage)
                    .setBinding(value -> storage.stagedPipeline.put(opt.property(), value),
                            () -> PipelineOptions.saved().getOrDefault(opt.property(), opt.defaultValue())));
        }
        page.addOptionGroup(pipeline);
        var actions = builder.createOptionGroup().setName(text("actions_group"));
        actions.addOption(builder.createExternalButtonOption(optionId("restore_defaults"))
                .setName(Component.translatable("farfield.settings.defaults"))
                .setTooltip(Component.translatable("farfield.settings.defaults_hint"))
                .setScreenConsumer(parent -> {
                    restoreAllDefaultsInSodium();
                    Minecraft.getInstance().gui.setScreen(parent);
                }));
        actions.addOption(builder.createExternalButtonOption(optionId("pipeline_screen"))
                .setName(Component.translatable("farfield.pipeline.title"))
                .setTooltip(Component.translatable("farfield.pipeline.hint"))
                .setScreenConsumer(parent -> Minecraft.getInstance().gui.setScreen(
                        FarFieldSettingsScreen.openPipelineScreen(parent, SodiumSettingsIntegration::pipelineScreenSaved))));
        actions.addOption(builder.createExternalButtonOption(optionId("monitor"))
                .setName(Component.translatable("farfield.monitor.title"))
                .setTooltip(Component.translatable("farfield.monitor.entry_hint"))
                .setScreenConsumer(parent->dev.farfield.client.monitor.MonitorUi.open(parent,SodiumSettingsIntegration::monitorApplied)));
        actions.addOption(builder.createExternalButtonOption(optionId("reset_cache"))
                .setName(Component.translatable("farfield.settings.reset_cache"))
                .setTooltip(Component.translatable("farfield.settings.reset_cache_hint"))
                .setEnabledProvider(state -> FarFieldClient.canResetCache(), ConfigState.UPDATE_ON_REBUILD, ConfigState.UPDATE_ON_APPLY)
                .setScreenConsumer(parent -> CacheResetUi.confirm(parent,
                        (message, failed) -> notice(parent, Component.translatable("farfield.settings.reset_cache_title"), message))));
        actions.addOption(builder.createExternalButtonOption(optionId("import_progress"))
                .setName(Component.translatable("farfield.import.title"))
                .setTooltip(Component.translatable("farfield.import.open_hint"))
                .setEnabledProvider(state -> Minecraft.getInstance().level != null, ConfigState.UPDATE_ON_REBUILD)
                .setScreenConsumer(parent -> Minecraft.getInstance().gui.setScreen(new ImportProgressScreen(parent))));
        actions.addOption(builder.createExternalButtonOption(optionId("cache_browser"))
                .setName(Component.translatable("farfield.cache.browser.title"))
                .setTooltip(Component.translatable("farfield.cache.browser.hint"))
                .setScreenConsumer(parent -> Minecraft.getInstance().gui.setScreen(new CacheBrowserScreen(parent))));
        page.addOptionGroup(actions);
        builder.registerOwnModOptions().addPage(page);
    }

    private static Component text(String name) { return Component.translatable("farfield.sodium." + name); }

    /** Refresh saved bindings after the child monitor applies, preserving unrelated Sodium drafts. */
    @SuppressWarnings({"rawtypes","unchecked"})
    private static void monitorApplied(FarFieldConfig before,FarFieldConfig after) {
        var config=ConfigManager.CONFIG;if(config==null)return;
        var replaced=new java.util.HashSet<net.caffeinemc.mods.sodium.client.config.structure.Option>();
        if(before.maxCpuMemoryMiB()!=after.maxCpuMemoryMiB())replaced.add(config.getOption(optionId("memory")));
        if(before.maxResidentTiles()!=after.maxResidentTiles())replaced.add(config.getOption(optionId("nodes")));
        if(before.gpuBudgetMiB()!=after.gpuBudgetMiB())replaced.add(config.getOption(optionId("gpu_budget")));
        if(before.distanceChunks()!=after.distanceChunks())replaced.add(config.getOption(optionId("distance")));
        if(before.visibleDistanceChunks()!=after.visibleDistanceChunks())replaced.add(config.getOption(optionId("visible_distance")));
        if(before.lodPixels()!=after.lodPixels())replaced.add(config.getOption(optionId("lod_pixels")));
        var drafts=new java.util.IdentityHashMap<StatefulOption,Object>();
        for(var mod:config.getModOptions())for(var page:mod.pages())if(page instanceof OptionPage options)
            for(var group:options.groups())for(var option:group.options())
                if(option instanceof StatefulOption stateful&&stateful.hasChanged()&&!replaced.contains(option))drafts.put(stateful,stateful.getValidatedValue());
        config.resetAllOptionsFromBindings();drafts.forEach(StatefulOption::modifyValue);
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    private static void pipelineScreenSaved() {
        var config=ConfigManager.CONFIG;if(config==null)return;
        var replaced=new java.util.HashSet<net.caffeinemc.mods.sodium.client.config.structure.Option>();
        for(var opt:PipelineOptions.OPTIONS)replaced.add(config.getOption(optionId(opt.sodiumKey())));
        var drafts=new java.util.IdentityHashMap<StatefulOption,Object>();
        for(var mod:config.getModOptions())for(var page:mod.pages())if(page instanceof OptionPage options)
            for(var group:options.groups())for(var option:group.options())
                if(option instanceof StatefulOption stateful&&stateful.hasChanged()&&!replaced.contains(option))drafts.put(stateful,stateful.getValidatedValue());
        config.resetAllOptionsFromBindings();drafts.forEach(StatefulOption::modifyValue);
    }

    private static void applyPipelinePresetInSodium(Map<String, Boolean> preset) {
        if (ConfigManager.CONFIG == null) return;
        for (var opt : PipelineOptions.OPTIONS) {
            if (PipelineOptions.fixedByJvm(opt)) continue;
            Boolean val = preset.get(opt.property());
            if (val != null) restore(opt.sodiumKey(), val);
        }
    }

    private static void restoreAllDefaultsInSodium() {
        if (ConfigManager.CONFIG == null) return;
        var d = FarFieldConfig.defaults();
        restore("render", d.enabled());
        restore("capture", d.captureEnabled());
        restore("distance", d.distanceChunks());
        restore("visible_distance", d.visibleDistanceChunks());
        restore("nodes", d.maxResidentTiles());
        restore("memory", d.maxCpuMemoryMiB());
        restore("sections", d.sectionsPerTick());
        restore("refresh", d.refreshSeconds());
        restore("ssao", d.ssaoEnabled());
        restore("prefer_oit", d.preferOit());
        restore("seed_preview", d.seedPreview());
        restore("ssao_strength", d.ssaoStrength());
        restore("gpu_budget", d.gpuBudgetMiB());
        restore("lod_pixels", d.lodPixels());
        applyPipelinePresetInSodium(PipelineOptions.defaultsMap());
    }

    private static BooleanOptionBuilder bool(ConfigBuilder builder, SettingsStorage storage, String name,
                                              Function<FarFieldConfig, Boolean> read, boolean defaultValue) {
        return builder.createBooleanOption(optionId(name)).setName(text(name)).setTooltip(text(name + ".tooltip"))
                .setDefaultValue(defaultValue).setStorageHandler(storage)
                .setBinding(value -> storage.staged.put(name, value), () -> read.apply(FarFieldClient.currentConfig()));
    }

    private static IntegerOptionBuilder integer(ConfigBuilder builder, SettingsStorage storage, String name,
                                                Function<FarFieldConfig, Integer> read, int defaultValue, int min, int max) {
        return builder.createIntegerOption(optionId(name)).setName(text(name)).setTooltip(text(name + ".tooltip"))
                .setRange(min, max, name.equals("nodes")?64:1).setDefaultValue(defaultValue).setStorageHandler(storage)
                .setValueFormatter(value -> name.equals("nodes")&&value==0?Component.translatable("farfield.settings.nodes.auto")
                        :Component.translatable("farfield.sodium." + name + ".value", value))
                .setBinding(value -> storage.staged.put(name, value), () -> read.apply(FarFieldClient.currentConfig()));
    }

    /** All changed bindings stage values; Sodium calls this shared storage once after the Apply batch. */
    private static final class SettingsStorage implements StorageEventHandler {
        private final Map<String, Object> staged = new HashMap<>();
        private final Map<String, Boolean> stagedPipeline = new LinkedHashMap<>();
        @Override public void afterSave() {
            if (staged.isEmpty() && stagedPipeline.isEmpty()) return;
            var current = FarFieldClient.currentConfig();
            var next = new FarFieldConfig(number("distance", current.distanceChunks()), number("nodes", current.maxResidentTiles()),
                    number("memory", current.maxCpuMemoryMiB()), number("sections", current.sectionsPerTick()),
                    number("refresh", current.refreshSeconds()), bool("render", current.enabled()), bool("capture", current.captureEnabled()),
                    bool("ssao", current.ssaoEnabled()), number("ssao_strength", current.ssaoStrength()),
                    number("gpu_budget",current.gpuBudgetMiB()),number("lod_pixels",current.lodPixels()),
                    bool("prefer_oit",current.preferOit()),number("visible_distance",current.visibleDistanceChunks()),
                    bool("seed_preview",current.seedPreview()));
            var pipelineCopy = new LinkedHashMap<>(stagedPipeline);
            staged.clear();
            stagedPipeline.clear();
            try {
                FarFieldClient.applyConfig(next);
                if (!pipelineCopy.isEmpty()) {
                    var previous = PipelineOptions.saved();
                    var merged = new LinkedHashMap<>(previous);
                    merged.putAll(pipelineCopy);
                    boolean synced = PipelineOptions.syncPackMeshEnable(previous, merged, pipelineCopy.keySet());
                    PipelineOptions.save(merged);
                    if (synced) pipelineScreenSaved();
                }
            } catch (IOException error) {
                FarField.LOGGER.warn("Cannot save FarField settings from Sodium; keeping the unapplied draft", error);
                pendingFailure = new FailedSave(Minecraft.getInstance().gui.screen(), next);
            }
        }
        private int number(String key, int fallback) { return (Integer) staged.getOrDefault(key, fallback); }
        private boolean bool(String key, boolean fallback) { return (Boolean) staged.getOrDefault(key, fallback); }
    }

    static void registerFeedback(IEventBus bus) { bus.addListener(SodiumSettingsIntegration::tick); }

    private static void tick(ClientTickEvent.Post event) {
        var failure = pendingFailure;
        if (failure == null) return;
        pendingFailure = null;
        Screen returnScreen = failure.parent() instanceof VideoSettingsScreen ? failure.parent() : createScreen(failure.parent());
        // afterSave has no failure result in Sodium's API. Restore its applied baseline only after
        // the complete Apply batch, then put the failed FarField edits back into the visible draft.
        // These public implementation methods are checked against the required Sodium 0.9.2 version.
        ConfigManager.CONFIG.resetAllOptionsFromBindings();
        var draft = failure.draft();
        restore("render", draft.enabled()); restore("capture", draft.captureEnabled());
        restore("distance", draft.distanceChunks()); restore("nodes", draft.maxResidentTiles());
        restore("visible_distance", draft.visibleDistanceChunks());
        restore("memory", draft.maxCpuMemoryMiB()); restore("sections", draft.sectionsPerTick());
        restore("refresh", draft.refreshSeconds());
        restore("ssao", draft.ssaoEnabled()); restore("ssao_strength", draft.ssaoStrength());
        restore("prefer_oit",draft.preferOit()); restore("seed_preview",draft.seedPreview());
        restore("gpu_budget",draft.gpuBudgetMiB()); restore("lod_pixels",draft.lodPixels());
        notice(returnScreen, Component.translatable("farfield.settings.title"), text("save_failed"));
    }

    @SuppressWarnings("unchecked")
    private static <V> void restore(String name, V value) {
        ((StatefulOption<V>) ConfigManager.CONFIG.getOption(optionId(name))).modifyValue(value);
    }

    private static void notice(Screen parent, Component title, Component message) {
        var mc = Minecraft.getInstance();
        mc.gui.setScreen(new AlertScreen(() -> mc.gui.setScreen(parent), title, message) {
            @Override public void onClose() { mc.gui.setScreen(parent); }
        });
    }

    /** Opens the real registered page; also used by the isolated integration probe. */
    public static Screen createScreen(Screen parent) {
        if (ConfigManager.CONFIG == null) throw new IllegalStateException("Sodium configuration is not initialized");
        for (var mod : ConfigManager.CONFIG.getModOptions()) {
            if (!FarField.MOD_ID.equals(mod.configId())) continue;
            for (var page : mod.pages()) if (page instanceof OptionPage options) return VideoSettingsScreen.createScreen(parent, options);
        }
        throw new IllegalStateException("FarField Sodium settings page was not registered");
    }
}
