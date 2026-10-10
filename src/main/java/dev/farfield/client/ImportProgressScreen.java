package dev.farfield.client;

import dev.farfield.client.importer.LocalWorldImporter;
import java.util.ArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** A live view of the existing Anvil importer; leaving the screen does not stop import. */
public final class ImportProgressScreen extends Screen {
    private final Screen parent;
    private final ClientLevel level;
    private Button cancel;

    public ImportProgressScreen(Screen parent) {
        super(Component.translatable("farfield.import.title"));
        this.parent = parent;
        level = Minecraft.getInstance().level;
    }

    private LocalWorldImporter.Progress progress() {
        return minecraft.level == level ? FarFieldClient.importProgress() : null;
    }

    @Override protected void init() {
        int buttonWidth = Math.min(150, (width - 26) / 2);
        int left = (width - buttonWidth * 2 - 6) / 2;
        cancel = addRenderableWidget(Button.builder(Component.translatable("farfield.import.cancel"), button -> {
            if (minecraft.level == level) FarFieldClient.cancelImport();
            updateCancel();
        }).bounds(left, height - 28, buttonWidth, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), button -> onClose())
                .bounds(left + buttonWidth + 6, height - 28, buttonWidth, 20).build());
        updateCancel();
    }

    private void updateCancel() {
        var progress = progress();
        cancel.active = progress != null && progress.state() == LocalWorldImporter.State.RUNNING;
    }

    @Override public void tick() { updateCancel(); }
    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.gui.setScreen(parent); }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.centeredText(font, title, width / 2, 16, 0xffffffff);
        var progress = progress();
        var lines = new ArrayList<Component>();
        if (progress == null) {
            lines.add(Component.translatable(minecraft.level != level ? "farfield.import.world_changed" : "farfield.import.none"));
            lines.add(Component.translatable("farfield.import.start_hint"));
        } else {
            lines.add(ImportProgressUi.stateText(progress));
            lines.add(Component.translatable("farfield.import.regions", progress.scannedRegions(), progress.totalRegions()));
            lines.add(Component.translatable("farfield.import.read", progress.discoveredChunks()));
            lines.add(Component.translatable("farfield.import.imported", progress.importedChunks(), progress.skippedChunks()));
            lines.add(Component.translatable("farfield.import.pending", progress.failedChunks(), progress.inFlightChunks()));
            if (progress.state() == LocalWorldImporter.State.RUNNING)
                lines.add(Component.translatable("farfield.import.cancel_hint"));
            else if (progress.inFlightChunks() > 0)
                lines.add(Component.translatable("farfield.import.finishing"));
            if (!progress.lastError().isEmpty()) {
                String error = progress.lastError();
                lines.add(Component.translatable("farfield.import.error", error.length() <= 512 ? error : error.substring(0, 509) + "..."));
            }
        }
        int y = 40;
        int maxY = height - 43;
        for (Component line : lines) {
            for (var part : font.split(line, Math.max(1, width - 30))) {
                if (y > maxY) return;
                graphics.centeredText(font, part, width / 2, y, 0xffdddddd);
                y += 11;
            }
            y += 3;
        }
    }
}
