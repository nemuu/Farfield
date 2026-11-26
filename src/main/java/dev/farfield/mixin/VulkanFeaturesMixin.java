package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.farfield.client.render.VulkanIndirectCount;
import java.util.HashSet;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = VulkanFeatureSets.class, remap = false)
public abstract class VulkanFeaturesMixin {
    @Inject(method = "optionalFeatureSets", at = @At("RETURN"), cancellable = true)
    private static void farfield$optionalIndirectCount(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        var sets = new HashSet<>(cir.getReturnValue());
        sets.add(VulkanIndirectCount.FEATURE);
        sets.add(dev.farfield.client.render.VulkanBda.FEATURE);
        sets.add(dev.farfield.client.render.VulkanBda.ATOMIC_INT64);
        sets.add(dev.farfield.client.render.VulkanSubmission.PRECISE_KEYS);
        sets.add(dev.farfield.client.render.VulkanMeshShader.FEATURE);
        cir.setReturnValue(sets);
    }
}
