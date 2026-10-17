package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;
import java.util.Objects;

/** One source revision and resource generation, published atomically with its immutable mesh. */
public record BuildArtifact(QuadMesh mesh,PackedGeometry geometry,long resourceGeneration,
                            long sourceRevision,long submittedNanos,dev.farfield.diagnostics.SourceTimeline.Receipt sourceReceipt) {
    public BuildArtifact(QuadMesh mesh,PackedGeometry geometry,long generation,long revision,long submitted){this(mesh,geometry,generation,revision,submitted,null);}
    public BuildArtifact {
        Objects.requireNonNull(mesh);Objects.requireNonNull(geometry);
        if(geometry.quads()!=mesh.quadCount()||sourceRevision<0)throw new IllegalArgumentException("Mismatched build artifact");
    }
    public long estimatedBytes(){return 128L+geometry.retainedBytes()+geometry.parts().size()*112L+geometry.usedMaterials().size()*32L;}
    /** Caller must prove that the persisted resource fingerprint and mesh source are unchanged. */
    public BuildArtifact forCompatibleResources(long generation) {
        return generation==resourceGeneration?this:new BuildArtifact(mesh,geometry,generation,sourceRevision,submittedNanos,sourceReceipt);
    }
    /** Classified local tokens retain the exact immutable mesh, resource and source identity. */
    public BuildArtifact withGeometry(PackedGeometry packed) {
        return packed==geometry?this:new BuildArtifact(mesh,packed,resourceGeneration,sourceRevision,submittedNanos,sourceReceipt);
    }
}
