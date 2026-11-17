package dev.farfield;

import com.mojang.logging.LogUtils;
import net.neoforged.fml.common.Mod;
import org.slf4j.Logger;

@Mod(FarField.MOD_ID)
public final class FarField {
    public static final String MOD_ID = "farfield";
    public static final Logger LOGGER = LogUtils.getLogger();

    public FarField() {
        PipelineOptions.apply();
        LOGGER.info("FarField initialized");
    }
}
