package dev.farfield.client.cache;

import dev.farfield.client.render.RenderTile;
import dev.farfield.lod.hierarchy.LodNodeKey;

/** A durable-copy receipt never owns geometry. GPU and disk lifetimes are independent of CPU payloads. */
public final class CpuGeometryResidency {
    private CpuGeometryResidency() {}
    public record Proof(LodNodeKey key,Object identity,RenderTile.CacheStamp stamp,long resources) {
        public static Proof of(RenderTile tile,long resources){return new Proof(tile.key(),tile.mesh().sourceIdentity(),tile.cacheStamp(),resources);}
    }
    /** A descriptor only satisfies streaming demand while its matching GPU allocation still exists. */
    public static boolean loadSatisfied(RenderTile tile,boolean uploaded){return tile!=null&&(tile.mesh().sourceAvailable()||uploaded);}
    /** Called on the owner after a completed cache write or a serial-owner manifest check. */
    public static RenderTile release(RenderTile tile,Proof proof,long resources,boolean uploaded){
        if(tile==null||proof==null||!uploaded||!tile.mesh().sourceAvailable()||tile.mesh().quadCount()==0
                ||proof.resources()!=resources||!tile.key().equals(proof.key())
                ||tile.mesh().sourceIdentity()!=proof.identity()||tile.cacheStamp()==null||!tile.cacheStamp().equals(proof.stamp()))return tile;
        return tile.withoutCpuPayload();
    }
}
