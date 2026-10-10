package dev.farfield.client;

import dev.farfield.FarField;
import java.io.IOException;
import java.util.function.BiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Shared confirmation for the independent screen and Sodium's native option page. */
final class CacheResetUi {
    private CacheResetUi() {}

    static void confirm(Screen parent, BiConsumer<Component, Boolean> feedback) {
        var mc = Minecraft.getInstance();
        if (!FarFieldClient.canResetCache()) return;
        var confirmedLevel = mc.level;
        mc.gui.setScreen(new ConfirmScreen(confirmed -> {
            Component result = null;
            boolean failed = false;
            if (confirmed && mc.level != confirmedLevel) {
                result = Component.translatable("farfield.settings.reset_cache_world_changed");
                failed = true;
            } else if (confirmed) {
                try {
                    FarFieldClient.resetCache();
                    result = Component.translatable("farfield.settings.reset_cache_done");
                } catch (IOException error) {
                    FarField.LOGGER.warn("Cannot reset FarField cache", error);
                    result = Component.translatable("farfield.settings.reset_cache_failed");
                    failed = true;
                }
            }
            mc.gui.setScreen(parent);
            if (result != null) feedback.accept(result, failed);
        }, Component.translatable("farfield.settings.reset_cache_title"),
                Component.translatable("farfield.settings.reset_cache_message"),
                Component.translatable("farfield.settings.reset_cache_confirm"), Component.translatable("gui.cancel")) {
            @Override protected void setInitialFocus() { setInitialFocus(noButton); }
        });
    }
}
