package dev.farfield.server.mixin;

import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The chunk's density samplers, for proving where an ore vein cannot apply (see worldgen.SurfacePruning). */
@Mixin(MaterialRuleContext.class)
public interface MaterialRuleContextAccess {
    @Accessor("densitySamplers") DensitySamplerSet farfield$densitySamplers();
}
