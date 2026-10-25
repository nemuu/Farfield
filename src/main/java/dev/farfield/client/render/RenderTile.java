package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Objects;

/** A mesh whose local origin is (chunkX * 16, minY, chunkZ * 16). */
public record RenderTile(LodNodeKey key, int minY, QuadMesh mesh, BuildArtifact artifact,float lodError,
                         CacheStamp cacheStamp,boolean knownEmpty) {
    /** Persistent provenance of this exact immutable mesh, independent of transient build sequence IDs. */
    public record CacheStamp(long source,long derived) {
        public CacheStamp { if(source<0||derived<0)throw new IllegalArgumentException("Negative cache stamp"); }
    }
    public RenderTile(LodNodeKey key,int minY,QuadMesh mesh,BuildArtifact artifact,float lodError,CacheStamp cacheStamp){
        this(key,minY,mesh,artifact,lodError,cacheStamp,false);
    }
    public static RenderTile empty(LodNodeKey key){return new RenderTile(key,key.originBlockY(),QuadMesh.empty(),null,0,null,true);}
    public RenderTile(LodNodeKey key,int minY,QuadMesh mesh,BuildArtifact artifact,float lodError){
        this(key,minY,mesh,artifact,lodError,null);
    }
    public RenderTile(LodNodeKey key,int minY,QuadMesh mesh){this(key,minY,mesh,null,-1);}
    public RenderTile(LodNodeKey key,int minY,QuadMesh mesh,BuildArtifact artifact){this(key,minY,mesh,artifact,-1);}
    public boolean terminalEmpty(){return knownEmpty;}
    /** GPU residency needs the source identity and bounds, not another owner of CPU upload bytes. */
    public RenderTile withoutUploadArtifact(){return artifact==null?this:new RenderTile(key,minY,mesh,null,lodError,cacheStamp,knownEmpty);}
    /** Node identity, bounds and LOD state survive independently of CPU geometry and upload bytes. */
    public RenderTile withoutCpuPayload(){
        var metadata=mesh.withoutCpuPayload();
        return metadata==mesh&&artifact==null?this:new RenderTile(key,minY,metadata,null,lodError,cacheStamp,knownEmpty);
    }
    public RenderTile withCacheStamp(long source,long derived){
        return new RenderTile(key,minY,mesh,artifact,lodError,new CacheStamp(source,derived),knownEmpty);
    }
    public int lodCode(){return terminalEmpty()?dev.farfield.lod.selection.ContentLod.EMPTY_CODE:dev.farfield.lod.selection.ContentLod.code(key.level(),lodError);}
    public RenderTile {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(mesh, "mesh");
        if(knownEmpty&&(mesh.quadCount()!=0||lodError!=0))throw new IllegalArgumentException("Invalid empty geometry certificate");
        if(!dev.farfield.lod.selection.ContentLod.validError(lodError))throw new IllegalArgumentException("Invalid reduction error");
        if(artifact!=null&&artifact.mesh()!=mesh)throw new IllegalArgumentException("Artifact belongs to another mesh");
        if (key.level() > GpuHierarchy.ROOT_LEVEL) throw new IllegalArgumentException("Renderer supports hierarchy levels 0 through " + GpuHierarchy.ROOT_LEVEL);
    }

    public int chunkX() { return key.originChunkX(); }
    public int chunkZ() { return key.originChunkZ(); }
}
