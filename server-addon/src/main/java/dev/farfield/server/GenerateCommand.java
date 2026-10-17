package dev.farfield.server;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.farfield.server.generation.GenerationService;
import dev.farfield.server.generation.GenerationArea;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

/** Positions use vanilla block coordinates; only the radius is measured in chunks. */
final class GenerateCommand {
    private GenerateCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> create(Handler handler) {
        return Commands.literal("generate")
                .then(Commands.argument("position", ColumnPosArgument.columnPos())
                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, GenerationService.MAX_RADIUS))
                                .executes(context -> handler.generate(context.getSource(),
                                        ColumnPosArgument.getColumnPos(context, "position").toChunkPos(),
                                        IntegerArgumentType.getInteger(context, "radius")))))
                .then(Commands.literal("~~")
                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, GenerationService.MAX_RADIUS))
                                .executes(context -> handler.generate(context.getSource(),
                                        ChunkPos.containing(BlockPos.containing(context.getSource().getPosition())),
                                        IntegerArgumentType.getInteger(context, "radius")))))
                .then(Commands.literal("chunks")
                        .then(Commands.argument("chunkX", IntegerArgumentType.integer(GenerationArea.MIN_CHUNK, GenerationArea.MAX_CHUNK))
                                .then(Commands.argument("chunkZ", IntegerArgumentType.integer(GenerationArea.MIN_CHUNK, GenerationArea.MAX_CHUNK))
                                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, GenerationService.MAX_RADIUS))
                                                .executes(context -> handler.generate(context.getSource(),
                                                        new ChunkPos(IntegerArgumentType.getInteger(context, "chunkX"),
                                                                IntegerArgumentType.getInteger(context, "chunkZ")),
                                                        IntegerArgumentType.getInteger(context, "radius")))))));
    }

    @FunctionalInterface
    interface Handler {
        int generate(CommandSourceStack source, ChunkPos center, int radius);
    }
}
