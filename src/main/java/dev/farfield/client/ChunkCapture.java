package dev.farfield.client;

import dev.farfield.lod.VoxelTile;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.material.NativeDetailCapture;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

/** Reads Minecraft objects only on the client thread; workers receive plain immutable data. */
public final class ChunkCapture {
    private static final Direction[] LIGHT_DIRECTIONS = Direction.values();
    private static final Direction[] SURFACE_DIRECTIONS = {Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH};
    private ChunkCapture() {}

    public static VoxelTile capture(LevelChunk chunk) {
        return captureRange(chunk, chunk.getMinY(), chunk.getHeight());
    }

    /** Captures only this world section; native AO may inspect its two-block lighting halo. */
    public static VoxelTile captureSection(LevelChunk chunk, int sectionY) {
        int minY = Math.multiplyExact(sectionY, 16);
        if (minY < chunk.getMinY() || minY + 16L > (long) chunk.getMinY() + chunk.getHeight())
            throw new IllegalArgumentException("Section outside known chunk height");
        return captureRange(chunk, minY, 16);
    }

    private static VoxelTile captureRange(LevelChunk chunk, int minY, int height) {
        if (!(chunk.getLevel() instanceof ClientLevel level))
            throw new IllegalArgumentException("FarField captures client chunks only");
        Channel solid = new Channel(Math.multiplyExact(256, height)), fluid = new Channel(256 * height);
        var pos = new BlockPos.MutableBlockPos();
        var sections = chunk.getSections();
        int originX = chunk.getPos().getMinBlockX(), originZ = chunk.getPos().getMinBlockZ();
        // ClientLevel.hasChunk() is unconditionally true; query actual client chunk storage for the halo.
        var details = new NativeDetailCapture(level,
                p -> level.getChunkSource().getChunk(p.getX() >> 4, p.getZ() >> 4, false) != null,
                chunk.getPos().x(), chunk.getPos().z(), minY, 1);
        int firstSection = Math.floorDiv(minY - chunk.getMinY(), 16);
        for (int sectionIndex = firstSection; sectionIndex < firstSection + (height + 15) / 16; sectionIndex++) {
            var section = sections[sectionIndex];
            if (section.hasOnlyAir()) continue;
            for (int y = 0; y < 16; y++) {
                int localY = (sectionIndex - firstSection) * 16 + y;
                if (localY >= height) break;
                for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) continue;
                    // A block entity with no block-state mesh still needs a
                    // conservative distant proxy. Its live BER content is dynamic.
                    boolean entityProxy = state.hasBlockEntity() && state.getRenderShape() == RenderShape.INVISIBLE;
                    boolean visibleSolid = entityProxy || state.getRenderShape() != RenderShape.INVISIBLE;
                    boolean hasFluid = !state.getFluidState().isEmpty();
                    if (!visibleSolid && !hasFluid) continue;
                    pos.set(originX + x, minY + localY, originZ + z);
                    int index = x + z * 16 + localY * 256;
                    int light = captureLight(level, pos);
                    if (entityProxy) solid.setEntityProxy(index, state, level, pos, light);
                    else if (visibleSolid) solid.set(index, state, level, pos, light);
                    if (hasFluid) fluid.set(index, state.getFluidState().createLegacyBlock(), level, pos, light);
                    if(!ModelBakeMode.shared()||!state.getBlock().getClass().getName().startsWith("net.minecraft.world.level.block.")
                            ||hasFluid&&!state.getFluidState().getType().getClass().getName().startsWith("net.minecraft.world.level.material."))
                        details.captureCell(x, localY, z, index);
                }
            }
        }
        VoxelTile primary = solid.tile(chunk.getPos().x(), chunk.getPos().z(), minY, height, details);
        return fluid.any() ? primary.withFluid(fluid.tile(chunk.getPos().x(), chunk.getPos().z(), minY, height, null)) : primary;
    }

    /** One conservative light sample per voxel; includes neighboring light at opaque surfaces. */
    public static int captureLight(BlockAndTintGetter world, BlockPos pos) {
        int block = world.getBrightness(LightLayer.BLOCK, pos), sky = world.getBrightness(LightLayer.SKY, pos);
        var sample = new BlockPos.MutableBlockPos();
        for (Direction direction : LIGHT_DIRECTIONS) {
            sample.setWithOffset(pos, direction);
            block = Math.max(block, world.getBrightness(LightLayer.BLOCK, sample));
            sky = Math.max(sky, world.getBrightness(LightLayer.SKY, sample));
        }
        return block | sky << 4;
    }

    /** Facing light, never light from an unrelated side of an opaque voxel. */
    public static long captureFaceLights(BlockAndTintGetter world, BlockPos pos, BlockState state) {
        long result = 0;
        boolean full = state.isCollisionShapeFullBlock(world, pos);
        for (int face = 0; face < 6; face++) {
            BlockPos sample = full ? pos.relative(SURFACE_DIRECTIONS[face]) : pos;
            int block = Math.max(state.getLightEmission(world, pos), world.getBrightness(LightLayer.BLOCK, sample));
            int sky = world.getBrightness(LightLayer.SKY, sample);
            result |= (long) (block | sky << 4) << (face * 8);
        }
        return result;
    }

    /** Shared mutable capture builder; immutable results are the only objects sent to workers. */
    public static final class Channel {
        private final VoxelTile.Builder cells;
        private final ArrayList<String> palette = new ArrayList<>();
        private final Map<String, Integer> paletteIds = new HashMap<>();
        private boolean occupied;
        public Channel(int count) {
            if (count < 1 || count > VoxelTile.MAX_CELLS) throw new IllegalArgumentException("Unsupported capture height");
            cells=new VoxelTile.Builder(count);palette.add("");
        }
        public void set(int index, BlockState state, BlockAndTintGetter world, BlockPos pos, int light) {
            var map = state.getMapColor(world, pos);
            var material = MaterialResolver.capture(state, world, pos);
            put(index, map == MapColor.NONE ? 0x858585 : map.col, material, light);
            cells.faceLights(index,captureFaceLights(world,pos,state));
        }
        /** Map-color volume, never a full-face occluder or a persisted BER frame. */
        public void setEntityProxy(int index, BlockState state, BlockAndTintGetter world, BlockPos pos, int light) {
            var map = state.getMapColor(world, pos);
            put(index, map == MapColor.NONE ? 0x858585 : map.col,
                    new MaterialResolver.CaptureMaterial("", -1, (byte) 0, (byte) 0), light);
        }
        /** Pure-data assembly after resource callbacks have been frozen by the client. */
        public void setPrepared(int index, int mapColor, MaterialResolver.CaptureMaterial material, int light) {
            put(index, mapColor, material, light);
        }
        /** Resolve a material name once; the returned ID belongs to this channel only. */
        public int bindMaterial(String key) {
            return paletteIds.computeIfAbsent(key, name -> { int id=palette.size();palette.add(name);return id; });
        }
        /** Numeric path: ID was obtained from bindMaterial on this channel. */
        public void setPrepared(int index,int color,int materialId,int tint,byte layer,byte occludes,int light) {
            occupied=true;cells.set(index,0xff000000|color,materialId,tint,light,Byte.toUnsignedInt(layer),Byte.toUnsignedInt(occludes));
        }
        public void setFaceLights(int index, long value) { cells.faceLights(index,value); }
        private int[] kernelMaterials;
        /**
         * A bake-kernel cell: metadata carries a global material ID ({@code keys}), bound to this channel's palette here,
         * in cell order like every other cell, so the palette is the one per-cell binding builds.
         */
        public void setKernel(int index,long appearance,int metadata,long faces,String[] keys) {
            int global=metadata&65535;
            if(kernelMaterials==null||kernelMaterials.length<keys.length){
                int old=kernelMaterials==null?0:kernelMaterials.length;
                kernelMaterials=kernelMaterials==null?new int[keys.length]:java.util.Arrays.copyOf(kernelMaterials,keys.length);
                java.util.Arrays.fill(kernelMaterials,old,keys.length,-1);
            }
            int local=kernelMaterials[global];
            if(local<0)kernelMaterials[global]=local=bindMaterial(keys[global]);
            occupied=true;cells.setPacked(index,appearance,(metadata&~65535)|local,faces);
        }
        /** Fluid channel only: the same fluid continues across this outward tile face, which is then no surface. */
        public void continues(int index, int face) { cells.continues(index,face); }
        public void setMissing(int index, String key, int light) {
            put(index, 0xff00ff, new MaterialResolver.CaptureMaterial(key, 0xffffffff, (byte) 0), light);
        }
        private void put(int index, int color, MaterialResolver.CaptureMaterial material, int light) {
            setPrepared(index,color,bindMaterial(material.key()),material.tint(),material.layer(),material.occlusion(),light);
        }
        public boolean any() { return occupied; }
        public VoxelTile tile(int x, int z, int minY, int height, NativeDetailCapture details) {
            return cells.build(x,z,minY,16,height,16,1,palette.toArray(String[]::new),
                    details==null?new int[0]:details.detailCells(),details==null?dev.farfield.lod.QuadMesh.empty():details.mesh());
        }
    }
}
