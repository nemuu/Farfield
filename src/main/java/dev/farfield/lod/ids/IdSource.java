package dev.farfield.lod.ids;

/**
 * The ID section store as the source of terrain content (farfield.idSource, default off unless DIRECT_L0),
 * and direct L0 mode (farfield.idDirectL0, default on).
 * <p>
 * Facts keep their metadata (revisions, content hashes, node stamps, air proofs, core counts), which scheduling,
 * derived-record staleness and recovery read, but no longer the core payload: each core record is a one-byte marker that
 * keeps the key discoverable. Every reader of content reads the ID store. Under {@link #DIRECT_L0}, L0 tiles never enter
 * {@code RocksDerivedStorage}: ID sections bake/mesh straight to {@code QuadMesh}/{@code RenderTile} and cache only in
 * {@code GeometryPageStore}, while L1–L7 coarse bricks still come from {@code IdWorld}.
 */
public final class IdSource {
    static { dev.farfield.PipelineOptions.apply(); }
    private IdSource(){}
    public static final boolean DIRECT_L0=dev.farfield.PipelineOptions.enabledByDefault("farfield.idDirectL0");
    public static final boolean ENABLED=Boolean.getBoolean("farfield.idSource")||DIRECT_L0;
    /** The payload marker written in place of a core record. */
    public static final byte[] MARKER={0x49};
    public static boolean marker(byte[] record){return record!=null&&record.length==1&&record[0]==MARKER[0];}
}
