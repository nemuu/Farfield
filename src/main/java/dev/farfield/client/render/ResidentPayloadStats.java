package dev.farfield.client.render;

import dev.farfield.lod.VoxelMemory;

/** Owner-thread accounting updated at publication/removal, never by scanning the scene for the UI. */
public final class ResidentPayloadStats {
    public record Snapshot(long sourceLogical,long sourceRetained,long uploadLogical,long uploadRetained,long metadataEstimate) {
        public static final Snapshot EMPTY=new Snapshot(0,0,0,0,0);
    }
    private long sourceLogical,sourceRetained,uploadLogical,uploadRetained,metadata;
    public void replace(RenderTile before,RenderTile after){replace(before,after,cost(before),cost(after));}
    /** Reuse the admission cost already calculated by the owner, avoiding another palette walk. */
    public void replace(RenderTile before,RenderTile after,long beforeCost,long afterCost){if(before!=null)add(before,-1,beforeCost);if(after!=null)add(after,1,afterCost);}
    private static long cost(RenderTile tile){return tile==null?0:VoxelMemory.estimatedBytes(tile.mesh())+(tile.artifact()==null?0:tile.artifact().estimatedBytes());}
    private void add(RenderTile tile,int sign,long cost){
        var mesh=tile.mesh();long source=mesh.residentSourceBytes();
        sourceLogical+=sign*mesh.byteSize();sourceRetained+=sign*source;
        long overhead=cost-source;
        if(tile.artifact()!=null){
            var artifact=tile.artifact();var packed=artifact.geometry();
            uploadLogical+=sign*packed.bytes();uploadRetained+=sign*packed.retainedBytes();
            overhead-=packed.retainedBytes();
        }
        metadata+=sign*overhead;
    }
    public Snapshot snapshot(){return new Snapshot(sourceLogical,sourceRetained,uploadLogical,uploadRetained,metadata);}
    public long totalBytes(){return sourceRetained+uploadRetained+metadata;}
    public void clear(){sourceLogical=sourceRetained=uploadLogical=uploadRetained=metadata=0;}
}
