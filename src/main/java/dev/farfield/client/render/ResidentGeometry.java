package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;

/** GPU ownership retains a source token and draw metadata, never CPU geometry or upload bytes. */
record ResidentGeometry(RenderTile tile) {
    ResidentGeometry { tile=tile.withoutCpuPayload(); }
    boolean sameSource(QuadMesh mesh){return tile.mesh().sourceIdentity()==mesh.sourceIdentity();}
}
