package dev.farfield.client;

import dev.farfield.client.importer.LocalWorldImporter;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBossEventPacket;
import net.minecraft.world.BossEvent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/** Client-only boss bar; all packets go to the local overlay and never to the server. */
final class ImportProgressUi {
    private final BossEvent bar = new BossEvent(UUID.randomUUID(), Component.empty(), BossEvent.BossBarColor.GREEN, BossEvent.BossBarOverlay.PROGRESS) {};
    private ClientLevel level;
    private boolean visible;
    private LocalWorldImporter.State lastState;
    private int terminalTicks;

    static void register(IEventBus bus) { bus.addListener(new ImportProgressUi()::tick); }

    static Component stateText(LocalWorldImporter.Progress progress) {
        String state = switch (progress.state()) {
            case RUNNING -> "running";
            case COMPLETED -> progress.failedChunks() > 0 ? "partial" : "completed";
            case CANCELLED -> "cancelled";
            case FAILED -> "failed";
        };
        return Component.translatable("farfield.import.state." + state);
    }

    private void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        var overlay = mc.gui.hud.getBossOverlay();
        var progress = FarFieldClient.importProgress();
        if (mc.level != level || progress == null) {
            if (visible) overlay.update(ClientboundBossEventPacket.createRemovePacket(bar.getId()));
            level = mc.level;
            visible = false;
            lastState = null;
            terminalTicks = 0;
            if (progress == null) return;
        }
        boolean running = progress.state() == LocalWorldImporter.State.RUNNING;
        if (progress.state() != lastState) { lastState = progress.state(); terminalTicks = 0; }
        if (running || progress.inFlightChunks() > 0) terminalTicks = 0;
        else if (++terminalTicks > 200) {
            if (visible) overlay.update(ClientboundBossEventPacket.createRemovePacket(bar.getId()));
            visible = false;
            return;
        }
        bar.setName(running ? Component.translatable("farfield.import.hud", progress.discoveredChunks(), progress.importedChunks(), progress.failedChunks(), progress.inFlightChunks())
                : Component.translatable("farfield.import.hud_done", stateText(progress), progress.importedChunks(), progress.failedChunks(), progress.inFlightChunks()));
        int completed = progress.importedChunks() + progress.skippedChunks() + progress.failedChunks();
        float read = progress.totalRegions() == 0 ? 0 : (float) progress.scannedRegions() / progress.totalRegions();
        float written = progress.discoveredChunks() == 0 ? 0 : (float) completed / progress.discoveredChunks();
        bar.setProgress(running || progress.inFlightChunks() > 0 ? Math.clamp((read + written) / 2, 0, .99f) : 1);
        bar.setColor(progress.failedChunks() > 0 || progress.state() == LocalWorldImporter.State.FAILED ? BossEvent.BossBarColor.RED
                : progress.state() == LocalWorldImporter.State.CANCELLED ? BossEvent.BossBarColor.YELLOW : BossEvent.BossBarColor.GREEN);
        if (!visible) { overlay.update(ClientboundBossEventPacket.createAddPacket(bar)); visible = true; }
        else {
            overlay.update(ClientboundBossEventPacket.createUpdateNamePacket(bar));
            overlay.update(ClientboundBossEventPacket.createUpdateProgressPacket(bar));
            overlay.update(ClientboundBossEventPacket.createUpdateStylePacket(bar));
        }
    }
}
