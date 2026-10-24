package dev.farfield.lod;

/** Conservative logical ownership estimate; shared strings are deliberately charged to every owner. */
public final class VoxelMemory {
    private VoxelMemory() {}
    public static long estimatedBytes(VoxelTile tile) {
        if(tile.isKnownEmpty())return 512; // Per-node state; zero channels are immutable shared constants.
        long cells=(long)tile.width()*tile.height()*tile.depth();
        // One appearance long and one metadata int per cell, detail indexes and a full-sized BitSet backing array.
        long bytes=512+cells*12+tile.detailCells().length*4L+((cells+63)/64)*8;
        if (tile.hasFaceLights()) bytes += 24 + cells * 8;
        bytes+=paletteBytes(tile.materialKeys())+estimatedBytes(tile.detailMesh());
        return bytes+(tile.hasFluid()?estimatedBytes(tile.fluid()):0);
    }
    public static long estimatedBytes(QuadMesh mesh){return 256L+(mesh.hasCompactRecords()?128:0)+mesh.residentSourceBytes()+paletteBytes(mesh.materialKeys());}
    private static long paletteBytes(String[] palette){
        long bytes=24L+palette.length*8L;
        for(String key:palette)bytes+=64L+((key.length()*2L+7)&~7L);
        return bytes;
    }
}
