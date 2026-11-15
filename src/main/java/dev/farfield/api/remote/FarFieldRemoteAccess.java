package dev.farfield.api.remote;

import dev.farfield.client.FarFieldClient;
import java.util.concurrent.CompletableFuture;

/** Client-only API v3, retaining v2 entry points. Invoke on the Minecraft client thread. */
public final class FarFieldRemoteAccess {
    public static final int API_VERSION = 3;
    private FarFieldRemoteAccess() {}
    public static RemoteSession open(RemoteWorldIdentity identity) { return FarFieldClient.openRemote(identity); }
    public static void close(RemoteSession session) { FarFieldClient.closeRemote(session); }
    /** Optional v2 extension: -1=index pending, 0=existing/native facts, 1=entire column absent.
     * Cached source recovery may fill absent facts, but must not replace existing local observations.
     * Companions discover this method before using it with older API v2 installations. */
    public static int cachedColumnState(RemoteSession session,int x,int z){return FarFieldClient.cachedRemoteColumnState(session,x,z);}
    /** Optional v3 extension: null while indexing, empty for native-owned/complete columns,
     * otherwise the missing section Ys. Hints may be incomplete; use offerMissing to preserve existing data. */
    public static int[] missingColumnSections(RemoteSession session,int x,int z){return FarFieldClient.missingRemoteColumnSections(session,x,z);}
    /** Visible repair hints may be conservative during indexing; offerMissing rechecks stored facts on the owner. */
    public static int[] missingDetailColumnSections(RemoteSession session,int x,int z){return FarFieldClient.missingRemoteDetailColumnSections(session,x,z);}
    /** Recovery only: recheck on the database owner and never replace readable existing facts or receipts. */
    public static CompletableFuture<RemoteCommitResult> offerMissing(RemoteSession session,RemoteFactsBatch batch){return FarFieldClient.offerMissingRemote(session,batch);}
    /** Optional v3 scheduling hint: bounded missing native sections currently blocking visible child groups. */
    public static java.util.List<dev.farfield.lod.hierarchy.LodNodeKey> detailSourceSections(RemoteSession session){return FarFieldClient.remoteDetailSections(session);}
    /** Optional v3 extension. A positive guard changes after native observation, cache reset or
     * guard eviction; zero means unavailable/native-owned. It is NOT proof that facts exist.
     * A single remote writer may reuse only its own acknowledged work while this guard matches. */
    public static long columnEpoch(RemoteSession session,int x,int z){return FarFieldClient.remoteColumnEpoch(session,x,z);}
    /** Future completion may occur on the I/O owner. Marshal UI/network acknowledgements onto the client thread. */
    public static CompletableFuture<RemoteCommitResult> offer(RemoteSession session, RemoteFactsBatch batch) {
        return FarFieldClient.offerRemote(session, batch);
    }
    /**
     * Optional extension: one remote column's complete native sections, admitted like the client's own native copies
     * (no fact pages or halo needed; neighbours are joined when LOD is built). COMMITTED means accepted for persistence.
     * LOCAL_PRIORITY when the column is natively loaded, RETRY under backpressure. Client thread only.
     */
    public static RemoteCommitResult.Status offerCores(RemoteSession session,int x,int z,java.util.List<dev.farfield.client.facts.NativeSectionSnapshot> cores){
        return FarFieldClient.offerRemoteCores(session,x,z,cores);
    }
    /** Optional extension: false while the client's build backlog is deep; admit no new cores until it drains. */
    public static boolean coreIntakeReady(RemoteSession session){return FarFieldClient.remoteCoreIntakeReady(session);}
    /** Unfinished LOD work for this session (queued and in-flight captures, builds and stores); -1 when it is not current. */
    public static long outstandingWork(RemoteSession session){return FarFieldClient.remoteOutstandingWork(session);}
    /** Unfinished work for sections the current view shows; -1 when the session is not current. */
    public static long viewWork(RemoteSession session){return FarFieldClient.remoteViewWork(session);}
    public static CompletableFuture<RemoteCommitResult> offerCoarse(RemoteSession session,RemoteCoarseBatch batch){return FarFieldClient.offerRemoteCoarse(session,batch);}
    /** Opt-in display estimates. Never authoritative facts or ordinary coarse records. */
    public static CompletableFuture<RemoteCommitResult> offerPreview(RemoteSession session,RemoteCoarseBatch batch){return FarFieldClient.offerRemotePreview(session,batch);}
}
