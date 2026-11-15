package dev.farfield.lod.ids;

/**
 * The ID section store as the source of terrain content (farfield.idSource, default off).
 * <p>
 * Facts keep their metadata (revisions, content hashes, node stamps, air proofs, core counts), which scheduling,
 * derived-record staleness and recovery read, but no longer the core payload: each core record is a one-byte marker that
 * keeps the key discoverable. Every reader of content (live and saved rebuilds, the ID world fill) reads the ID store.
 * The mode opens its own facts database namespace and resource identity, so caches of the two modes never mix.
 * It implies farfield.idStore and farfield.idBake.
 */
public final class IdSource {
    private IdSource(){}
    public static final boolean ENABLED=Boolean.getBoolean("farfield.idSource");
    /** The payload marker written in place of a core record. */
    public static final byte[] MARKER={0x49};
    public static boolean marker(byte[] record){return record!=null&&record.length==1&&record[0]==MARKER[0];}
}
