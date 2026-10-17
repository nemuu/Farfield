package dev.farfield.lod.facts;

import dev.farfield.api.remote.RemoteFactsBatch;
import dev.farfield.api.remote.RemoteCommitResult;
import dev.farfield.api.remote.RemoteCommitResult.SectionStatus;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.storage.WorldDatabase;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** The existing facts I/O owner invokes this; it never opens a second database or compares unrelated local epochs. */
public final class RemoteFactsCommitter {
    private static final byte[] PREFIX = "remote.section.v1/".getBytes(StandardCharsets.US_ASCII);
    private RemoteFactsCommitter() {}
    public record Commit(RemoteCommitResult result, Set<LodNodeKey> changed) {}
    public static final int MAX_GROUP_SECTIONS=32;

    public static Commit commit(WorldFactsStorage storage, RemoteFactsBatch incoming) throws IOException {
        return commitAll(storage,List.of(incoming),PREFIX).getFirst();
    }

    /** An integrated server shares local facts, but unrelated server epochs must not share receipts. */
    public static Commit commit(WorldFactsStorage storage,RemoteFactsBatch incoming,String sourceScope)throws IOException {
        return commitAll(storage,List.of(incoming),prefix(sourceScope)).getFirst();
    }
    private static byte[] prefix(String sourceScope){
        if(sourceScope==null||sourceScope.isBlank()||sourceScope.length()>512)throw new IllegalArgumentException("Invalid receipt source");
        byte[] identity;
        try{identity=java.security.MessageDigest.getInstance("SHA-256").digest(sourceScope.getBytes(StandardCharsets.UTF_8));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
        return ByteBuffer.allocate(PREFIX.length+1+identity.length).put(PREFIX).put((byte)'s').put(identity).array();
    }

    /** Disjoint section manifests, one receipt scope, one facts/mapping/reference WAL transaction. */
    public static List<Commit> commitGroup(WorldFactsStorage storage,List<RemoteFactsBatch> incoming,String sourceScope)throws IOException {
        return commitAll(storage,List.copyOf(incoming),sourceScope==null?PREFIX:prefix(sourceScope));
    }
    public static List<Commit> commitGroup(WorldFactsStorage storage,List<RemoteFactsBatch> incoming,String sourceScope,boolean missingOnly)throws IOException {
        return commitAll(storage,List.copyOf(incoming),sourceScope==null?PREFIX:prefix(sourceScope),missingOnly);
    }
    private static List<Commit> commitAll(WorldFactsStorage storage,List<RemoteFactsBatch> incoming,byte[] prefix)throws IOException {
        return commitAll(storage,incoming,prefix,false);
    }
    private static List<Commit> commitAll(WorldFactsStorage storage,List<RemoteFactsBatch> incoming,byte[] prefix,boolean missingOnly)throws IOException {
        if(incoming.isEmpty()||incoming.size()>4)throw new IllegalArgumentException("Invalid remote group size");
        var requested=new ArrayList<RemoteFactsBatch.Section>();var unique=new HashSet<LodNodeKey>();long bytes=0;
        for(var batch:incoming){bytes=Math.addExact(bytes,batch.estimatedBytes());for(var section:batch.sections()){
            if(!unique.add(section.facts().key()))throw new IllegalArgumentException("Overlapping remote groups require ordered separate commits");
            requested.add(section);
        }}
        if(requested.size()>MAX_GROUP_SECTIONS||bytes>RemoteFactsBatch.MAX_BYTES)throw new IllegalArgumentException("Remote group exceeds budget");
        long started=dev.farfield.diagnostics.PerformanceMetrics.start();
        var accepted = new ArrayList<RemoteFactsBatch.Section>();
        var outcomes = new LinkedHashMap<LodNodeKey, SectionStatus>();
        // Preflight the entire batch before any writes, including equal-version content conflicts.
        for (var section : requested) {
            var key = section.facts().key();
            if(missingOnly){
                boolean readable;
                try{readable=storage.load(key).isPresent();}catch(IOException rejected){readable=false;}
                if(readable){outcomes.put(key,SectionStatus.DUPLICATE);continue;}
            }
            byte[] previous = storage.database().get(WorldDatabase.Family.META, key(prefix,key));
            if (previous == null) { accepted.add(section); outcomes.put(key, SectionStatus.STORED); continue; }
            if (previous.length != 40) throw new IOException("Invalid remote receipt for " + key);
            var data = ByteBuffer.wrap(previous); long revision = data.getLong();
            if (revision <= 0) throw new IOException("Invalid remote revision for " + key);
            if (section.serverRevision() < revision) { outcomes.put(key, SectionStatus.STALE); continue; }
            if (section.serverRevision() == revision) {
                byte[] hash = new byte[32]; data.get(hash);
                if (!Arrays.equals(hash, HexFormat.of().parseHex(section.facts().contentHash())))
                    throw new IOException("Remote content changed without advancing its revision: " + key);
                // A receipt alone cannot prove the local source survived corruption/eviction.
                // Keep valid newer native observations, but repair a missing or rejected record.
                boolean readable;
                try { readable = storage.load(key).isPresent(); }
                catch (IOException rejected) { readable = false; }
                if (!readable) { accepted.add(section); outcomes.put(key, SectionStatus.STORED); continue; }
                outcomes.put(key, SectionStatus.DUPLICATE); continue;
            }
            accepted.add(section); outcomes.put(key, SectionStatus.STORED);
        }
        dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.REMOTE_CHECK,started);
        Set<LodNodeKey> changed = accepted.isEmpty() ? Set.of() : storage.saveBatch(
                accepted.stream().map(RemoteFactsBatch.Section::facts).toList(), batch -> {
                    for (var section : accepted) batch.put(WorldDatabase.Family.META, key(prefix,section.facts().key()),
                            ByteBuffer.allocate(40).putLong(section.serverRevision())
                                    .put(HexFormat.of().parseHex(section.facts().contentHash())).array());
                });
        var results=new ArrayList<Commit>(incoming.size());
        for(var batch:incoming){
            var statuses=new LinkedHashMap<LodNodeKey,SectionStatus>();var updates=new LinkedHashSet<LodNodeKey>();
            for(var section:batch.sections()){var key=section.facts().key();statuses.put(key,outcomes.get(key));if(changed.contains(key))updates.add(key);}
            results.add(new Commit(new RemoteCommitResult(RemoteCommitResult.Status.COMMITTED,statuses),Set.copyOf(updates)));
        }
        return List.copyOf(results);
    }
    private static byte[] key(byte[] prefix,LodNodeKey key) {
        return ByteBuffer.allocate(prefix.length + 12).put(prefix).putInt(key.x()).putInt(key.y()).putInt(key.z()).array();
    }
}
