package dev.farfield.server.client;

import dev.farfield.api.remote.*;
import dev.farfield.client.ResourceCacheIdentity;
import dev.farfield.client.facts.*;
import dev.farfield.lod.*;
import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.server.*;
import dev.farfield.server.protocol.*;
import dev.farfield.server.storage.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

/**
 * Bounded transfers, representative section bakes and core imports. Every queue has backpressure. Several transfers
 * may be open at once. With farfield.server.fastPreview a column bakes all its sections in one background job from
 * published resources and commits them in small batches; otherwise, and for columns needing client-only
 * preparation, sections are prepared one by one on the client thread, one column at a time.
 */
final class CoarseReceiver implements AutoCloseable {
    private static final boolean FAST=dev.farfield.server.FastDefaults.supply();
    /** Fast mode commits whole columns, at most four at once: coarse commits share the remote I/O lane with native facts. */
    private static final int MAX_INCOMING=FAST?32:8,BATCH_TILES=FAST?32:4,MAX_COMMITS=FAST?12:Integer.MAX_VALUE;
    private int commitsInFlight;
    private final Packets.World world;private final RemoteSession session;
    private final TransferBudget window;
    private final ColumnWriteback writes=new ColumnWriteback(e->FarFieldServer.LOGGER.warn("Coarse cache write failed",e));
    /** One worker; its queue holds the jobs of all open transfers in fast mode. */
    private final ThreadPoolExecutor worker=new ColumnIoExecutor("FarField-coarse-client",FAST?128:2,writes,()->CoarseReceiver.this.closed);
    private final ConcurrentLinkedQueue<Runnable> completions=new ConcurrentLinkedQueue<>();
    private final net.minecraft.client.multiplayer.ClientLevel level;
    private final net.minecraft.client.multiplayer.ClientPacketListener connection;
    private final Path previewRoot;private ColumnFiles previewFiles;private ColumnFiles files;private volatile TerrainRebaker baker;private String resource;
    private volatile boolean closed;private long newest,bytes,cacheHits,sections,unknown,errors,appliedNodes,fastColumns,fastFallbacks,warmed;
    private final LinkedHashMap<Long,Incoming> incomings=new LinkedHashMap<>();
    /** The one incoming whose sections are prepared on the client thread, which shares the baker's preparation state. */
    private Incoming clientPrepared;
    private final ArrayDeque<Early> early=new ArrayDeque<>();private long previewApplied;
    private record Early(Packets.CoarseOffer offer,boolean preview){}
    private boolean replayNeeded;
    CoarseReceiver(Packets.World world,RemoteSession session,Path root,TransferBudget window){
        this.world=world;this.session=session;previewRoot=root.resolve("seed-preview-v1");var mc=Minecraft.getInstance();level=mc.level;connection=mc.getConnection();
        this.window=window;
        baker=new TerrainRebaker(level);resource=ResourceCacheIdentity.current();
        submit(null,()->{var opened=new ColumnFiles(root.resolve("coarse-v1"),128L*1024*1024);writes.watch(opened);complete(()->{files=opened;
            while(!early.isEmpty()){var p=early.poll();receive(p.offer(),p.preview());}});});
    }
    void offer(Packets.CoarseOffer offer){offer(offer,false);}
    void offer(Packets.CoarseOffer offer,boolean preview){
        if(closed||!world.nonce().equals(offer.nonce())||offer.transfer()<=newest)return;
        newest=offer.transfer();
        if(outside(offer)||preview&&!previewEnabled()){receipt(offer,2);return;}
        if(incomings.size()+early.size()>=MAX_INCOMING){receipt(offer,2);return;}
        if(files==null){early.add(new Early(offer,preview));return;}receive(offer,preview);
    }
    private void receive(Packets.CoarseOffer offer,boolean preview){
        var lease=window.acquire(offer.wireBytes());if(lease==null){receipt(offer,2);return;}
        var in=new Incoming(offer,lease,preview);incomings.put(offer.transfer(),in);
        submit(in,()->{
            if(preview&&previewFiles==null){previewFiles=new ColumnFiles(previewRoot,32L*1024*1024);writes.watch(previewFiles);}
            in.cache=preview?previewFiles:files;
            VersionedColumn old;
            try{old=in.cache.read(namespace(offer.level()),offer.x(),offer.z());if(old!=null)validate(offer,CoarseCodec.decode(old.data()));}
            catch(IOException|IllegalArgumentException bad){in.cache.discard(namespace(offer.level()),offer.x(),offer.z());old=null;}
            if(old!=null&&(old.revision()>offer.revision()||old.revision()==offer.revision()&&!old.data().hash().equals(offer.hash())))throw new IOException("Non-monotonic coarse source");
            if(old!=null&&old.data().hash().equals(offer.hash())){
                var column=new VersionedColumn(offer.revision(),old.data());cacheHits++;
                if(old.revision()!=offer.revision())persist(in,column);else decoded(in,column);
            }else complete(()->{if(open(in)){in.bytes=new byte[offer.wireBytes()];receipt(offer,0);}});
        });
    }
    void fragment(Packets.CoarseFragment part){
        if(closed||!world.nonce().equals(part.nonce()))return;
        var in=incomings.get(part.transfer());if(in==null||in.bytes==null)return;
        if(in.offset!=part.offset()||part.bytes().length>in.bytes.length-in.offset){reject(in);return;}
        System.arraycopy(part.bytes(),0,in.bytes,in.offset,part.bytes().length);in.offset+=part.bytes().length;bytes+=part.bytes().length;
        if(in.offset!=in.bytes.length)return;
        byte[] data=in.bytes;in.bytes=null;
        submit(in,()->{var value=new ColumnCodec.Encoded(in.offer.hash(),in.offer.rawBytes(),data);validate(in.offer,CoarseCodec.decode(value));persist(in,new VersionedColumn(in.offer.revision(),value));});
    }
    private void persist(Incoming in,VersionedColumn column){
        var held=in.lease.retain();
        writes.enqueue(in.cache,namespace(in.offer.level()),in.offer.x(),in.offer.z(),column,()->!closed&&!in.cancelled).whenComplete((ignored,error)->{
            try{
                if(error!=null)complete(()->{errors++;reject(in);});
                else if(!closed&&!in.cancelled)try{decoded(in,column);}catch(IOException bad){complete(()->{errors++;reject(in);});}
            }finally{held.close();}
        });
    }
    private void decoded(Incoming in,VersionedColumn value)throws IOException{
        var column=CoarseCodec.decode(value.data());validate(in.offer,column);
        if(column.bytes()>12L*1024*1024)throw new IOException("Decoded coarse column exceeds budget");
        complete(()->{if(!open(in))return;
            in.column=column;in.section=column.grid().highestOccupiedSection();in.first=in.section;in.remaining=column.grid().height/16;in.resource=resource;
            if(FAST)bakeColumn(in);});
    }
    /** Fast path: every section of the column in one background job, from the resources the client has published. */
    private void bakeColumn(Incoming in){
        in.busy=true;
        var activeBaker=baker;
        submit(in,()->{
            var grid=in.column.grid();int scale=1<<in.offer.level();int lowest=grid.minY/16,highest=(grid.minY+grid.height)/16-1;
            var tiles=new ArrayList<Map.Entry<LodNodeKey,VoxelTile>>(highest-lowest+1);
            for(int section=highest;section>=lowest;section--){
                if(closed||in.cancelled)return;
                if(grid.isAirSection(section)&&grid.isAirSection(section-1)&&grid.isAirSection(section+1)){
                    tiles.add(Map.entry(new LodNodeKey(in.offer.level(),in.offer.x(),section,in.offer.z()),
                            VoxelTile.emptyBrick(in.offer.x()*scale,in.offer.z()*scale,section*16*scale,scale)));
                    continue;
                }
                var facts=assemble(grid,section);
                var prepared=activeBaker.prepareOffThread(facts,scale);
                if(prepared==null){
                    var states=new HashSet<String>();var biomes=new HashSet<String>();activeBaker.collectMissing(facts,states,biomes);
                    complete(()->{if(!open(in))return;in.busy=false;
                        // Nothing to resolve: a state needs client-only preparation, so this column takes the client path.
                        if(states.isEmpty()&&biomes.isEmpty()){in.clientPath=true;fastFallbacks++;}
                        else{in.warmStates.addAll(states);in.warmBiomes.addAll(biomes);}
                    });
                    return;
                }
                tiles.add(Map.entry(new LodNodeKey(in.offer.level(),in.offer.x(),section,in.offer.z()),rescale(prepared.bake(),in.offer.level())));
            }
            complete(()->{if(open(in)){in.tiles=tiles;in.busy=false;fastColumns++;}});
        });
    }
    private static WorldSectionFacts assemble(NativeColumn grid,int section){
        return FactsAssembler.assemble(new LodNodeKey(0,grid.x,section,grid.z),grid.minY,grid.height,grid.sky,new FactsAssembler.Source(){
            private boolean inside(int x,int z){return x>>4==grid.x&&z>>4==grid.z;}
            public String blockState(int x,int y,int z){return inside(x,z)?grid.block(x,y,z):null;}
            public String biome(int x,int y,int z){return inside(x,z)?grid.biome(x>>2,y>>2,z>>2):null;}
            // Fast mode lights uncaptured neighbors with open sky, so a terrain frontier is a lit cliff, not a black wall.
            public int light(int x,int y,int z,boolean sky){return inside(x,z)?grid.light(x,y,z,sky):FAST&&sky&&grid.sky?15:0;}
        });
    }
    void unknown(Packets.CoarseUnknown value){if(!closed&&world.nonce().equals(value.nonce()))unknown++;}
    void frame(){
        if(closed)return;var mc=Minecraft.getInstance();
        if(mc.level!=level||mc.getConnection()!=connection){close();return;}
        for(int i=0;i<64;i++){var done=completions.poll();if(done==null)break;done.run();}
        if(!ResourceCacheIdentity.current().equals(resource)){
            // Completed representative nodes have no native facts to rebake from. Renew
            // the demand too, so the server reoffers them and the local raw cache can replay.
            replayNeeded=true;
            resource=ResourceCacheIdentity.current();baker.cancelPreparation();baker=new TerrainRebaker(level);
            if(!incomings.isEmpty()){new ArrayList<>(incomings.values()).forEach(this::reject);return;}
        }
        for(var in:new ArrayList<>(incomings.values())){
            if(!open(in))continue;
            if(outside(in.offer)||in.preview&&!previewEnabled()){reject(in);continue;}
            if(in.busy||in.column==null)continue;
            if(FAST&&!in.clientPath)fastFrame(in);else clientFrame(in);
        }
    }
    private void fastFrame(Incoming in){
        if(!in.warmStates.isEmpty()||!in.warmBiomes.isEmpty()){
            try{
                var waiting=baker.warmKeys(in.warmStates,in.warmBiomes);warmed+=in.warmStates.size()-waiting.size()+in.warmBiomes.size();
                in.warmStates.retainAll(waiting);in.warmBiomes.clear();
            }catch(RuntimeException failure){in.warmStates.clear();in.warmBiomes.clear();in.clientPath=true;fastFallbacks++;return;}
            if(in.warmStates.isEmpty())bakeColumn(in); // otherwise a model projection is still running; try next frame
            return;
        }
        if(in.tiles==null)return;
        if(in.committed==in.tiles.size()){finish(in);return;}
        if(commitsInFlight>=MAX_COMMITS)return;
        var batch=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(int i=in.committed;i<in.tiles.size()&&batch.size()<BATCH_TILES;i++)batch.put(in.tiles.get(i).getKey(),in.tiles.get(i).getValue());
        int size=batch.size();in.busy=true;
        commit(in,new RemoteCoarseBatch(in.resource,in.offer.revision(),in.offer.hash(),batch),()->{in.committed+=size;sections+=size;});
    }
    /** Client path: one section at a time, prepared on the client thread. */
    private void clientFrame(Incoming in){
        if(clientPrepared!=null&&clientPrepared!=in)return;
        clientPrepared=in;
        if(in.remaining==0){clientPrepared=null;finish(in);return;}
        if(in.tile!=null){
            var key=new LodNodeKey(in.offer.level(),in.offer.x(),in.section,in.offer.z());in.busy=true;
            commit(in,new RemoteCoarseBatch(in.resource,in.offer.revision(),in.offer.hash(),Map.of(key,in.tile)),()->{
                sections++;in.tile=null;in.facts=null;in.remaining--;in.section--;
                if(in.section<in.column.grid().minY/16)in.section=(in.column.grid().minY+in.column.grid().height)/16-1;
            });
            return;
        }
        if(in.facts==null){
            in.busy=true;submit(in,()->{var facts=assemble(in.column.grid(),in.section);complete(()->{if(open(in)){in.facts=facts;in.busy=false;}});});return;
        }
        try{
            var prepared=baker.prepareCoarse(in.facts,1<<in.offer.level());if(prepared==null)return;
            if(prepared.estimatedWorkBytes()>48L*1024*1024)throw new IllegalStateException("Coarse bake exceeds work reservation");
            in.busy=true;
            IoAction bake=()->{var tile=rescale(prepared.bake(),in.offer.level());complete(()->{if(open(in)){in.tile=tile;in.busy=false;}});};
            if(prepared.backgroundSafe())submit(in,bake);else bake.run();
        }catch(Exception error){errors++;FarFieldServer.LOGGER.warn("Cannot bake representative terrain",error);reject(in);}
    }
    private void commit(Incoming in,RemoteCoarseBatch batch,Runnable committed){
        commitsInFlight++;
        (in.preview?FarFieldRemoteAccess.offerPreview(session,batch):FarFieldRemoteAccess.offerCoarse(session,batch)).whenComplete((result,error)->complete(()->{
            commitsInFlight--;
            if(!open(in))return;in.busy=false;
            if(error!=null){errors++;FarFieldServer.LOGGER.warn("Coarse import failed",error);reject(in);return;}
            if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField coarse commit preview={} level={} x={} z={} status={} sections={} stale={}",
                    in.preview,in.offer.level(),in.offer.x(),in.offer.z(),result.status(),result.sections().size(),
                    result.sections().values().stream().filter(s->s==dev.farfield.api.remote.RemoteCommitResult.SectionStatus.STALE).count());
            switch(result.status()){
                case COMMITTED,LOCAL_PRIORITY -> committed.run();
                case STALE_SESSION,UNAVAILABLE -> reject(in);
                default -> { /* Keep the bounded slot and retry on a later frame; no wire acknowledgement yet. */ }
            }
        }));
    }
    private void finish(Incoming in){
        receipt(in.offer,1);incomings.remove(in.offer.transfer());in.lease.close();
        if(in.preview)previewApplied++;else appliedNodes++;
    }
    /** Only channels are rescaled. Native-detail coordinates may never be multiplied into fabricated blocks. */
    static VoxelTile rescale(VoxelTile tile,int level){
        int scale=1<<level;
        if(tile.isKnownEmpty())return VoxelTile.emptyBrick(tile.chunkX()*scale,tile.chunkZ()*scale,tile.minY()*scale,scale);
        var result=new VoxelTile(tile.chunkX()*scale,tile.chunkZ()*scale,tile.minY()*scale,16,16,16,scale,
                tile.colors(),tile.materialKeys(),tile.materialIds(),tile.tints(),tile.lights(),tile.layers(),new int[0],QuadMesh.empty(),tile.occlusionMasks());
        if(tile.faceLights()!=null)result=result.withFaceLights(tile.faceLights());
        float[] error=new float[8];Arrays.fill(error,scale*1.732051f);result=result.withLodErrors(error);
        if(tile.hasFluid())result=result.withFluid(rescale(tile.fluid(),level));return result;
    }
    private void validate(Packets.CoarseOffer offer,CoarseColumn column)throws IOException{
        if(column.level()!=offer.level()||column.x()!=offer.x()||column.z()!=offer.z()||column.worldMinY()!=world.minY()||column.worldHeight()!=world.height()||column.sky()!=world.sky())throw new IOException("Coarse world/node mismatch");
    }
    private static boolean previewEnabled(){return dev.farfield.client.FarFieldClient.currentConfig().seedPreview();}
    private String namespace(int level){return world.dimension()+"/"+level;}
    private boolean outside(Packets.CoarseOffer offer){var p=Minecraft.getInstance().player;return p==null||new CoarseOrder.Key(offer.level(),offer.x(),offer.z()).outside(p.chunkPosition().x(),p.chunkPosition().z(),world.radius());}
    private void receipt(Packets.CoarseOffer offer,int result){if(!closed&&connection==Minecraft.getInstance().getConnection())ClientPacketDistributor.sendToServer(new Packets.CoarseReceipt(world.nonce(),offer.transfer(),result));}
    void retire(long id){early.removeIf(p->p.offer().transfer()==id);var in=incomings.get(id);if(in!=null)reject(in);}
    private boolean open(Incoming in){return !in.cancelled&&incomings.get(in.offer.transfer())==in;}
    private void reject(Incoming in){
        in.cancelled=true;
        if(incomings.remove(in.offer.transfer(),in)){receipt(in.offer,2);in.bytes=null;in.lease.close();}
        if(clientPrepared==in){clientPrepared=null;baker.cancelPreparation();}
    }
    private void complete(Runnable work){if(!closed)completions.add(()->{if(!closed)work.run();});}
    private void submit(Incoming in,IoAction action){
        var held=in==null?null:in.lease.retain();
        try{worker.execute(()->{try{if(closed||in!=null&&in.cancelled)return;action.run();}
            catch(Exception error){complete(()->{errors++;FarFieldServer.LOGGER.warn("Coarse receive failed",error);if(in!=null)reject(in);else close();});}
            finally{if(held!=null)held.close();}});}
        catch(RejectedExecutionException full){if(held!=null)held.close();if(in!=null)reject(in);else close();}
    }
    String status(){return "previewApplied="+previewApplied+", coarseBytes="+bytes+", coarseCacheHits="+cacheHits+", coarseSections="+sections+", coarseUnknown="+unknown
            +", coarseErrors="+errors+", coarsePending="+incomings.size()+", fastColumns="+fastColumns+", fastFallbacks="+fastFallbacks+", warmed="+warmed;}
    boolean needsReplay(){return replayNeeded;}
    long appliedNodes(){return appliedNodes;}
    @Override public void close(){closed=true;new ArrayList<>(incomings.values()).forEach(this::reject);early.clear();baker.cancelPreparation();worker.shutdown();completions.clear();}
    private interface IoAction{void run()throws Exception;}
    private static final class Incoming {
        final Packets.CoarseOffer offer;final TransferBudget.Lease lease;final boolean preview;ColumnFiles cache;volatile boolean cancelled;byte[] bytes;int offset,section,first,remaining;
        boolean busy,clientPath;CoarseColumn column;WorldSectionFacts facts;VoxelTile tile;String resource;
        List<Map.Entry<LodNodeKey,VoxelTile>> tiles;int committed;
        final Set<String> warmStates=new HashSet<>(),warmBiomes=new HashSet<>();
        Incoming(Packets.CoarseOffer offer,TransferBudget.Lease lease,boolean preview){this.offer=offer;this.lease=lease;this.preview=preview;}
    }
}
