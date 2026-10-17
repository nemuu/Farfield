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

/** One transfer, one representative section bake and one core import. Every queue has backpressure. */
final class CoarseReceiver implements AutoCloseable {
    private final Packets.World world;private final RemoteSession session;
    private final TransferBudget window;
    private final ColumnWriteback writes=new ColumnWriteback(e->FarFieldServer.LOGGER.warn("Coarse cache write failed",e));
    private final ThreadPoolExecutor worker=new ColumnIoExecutor("FarField-coarse-client",2,writes,()->CoarseReceiver.this.closed);
    private final ConcurrentLinkedQueue<Runnable> completions=new ConcurrentLinkedQueue<>();
    private final net.minecraft.client.multiplayer.ClientLevel level;
    private final net.minecraft.client.multiplayer.ClientPacketListener connection;
    private final Path previewRoot;private ColumnFiles previewFiles;private ColumnFiles files;private TerrainRebaker baker;private String resource;
    private volatile boolean closed;private long newest,bytes,cacheHits,sections,unknown,errors,appliedNodes;
    private Incoming incoming;private Early early;private long previewApplied;
    private record Early(Packets.CoarseOffer offer,boolean preview){}
    private boolean replayNeeded;
    CoarseReceiver(Packets.World world,RemoteSession session,Path root,TransferBudget window){
        this.world=world;this.session=session;previewRoot=root.resolve("seed-preview-v1");var mc=Minecraft.getInstance();level=mc.level;connection=mc.getConnection();
        this.window=window;
        baker=new TerrainRebaker(level);resource=ResourceCacheIdentity.current();
        submit(null,()->{var opened=new ColumnFiles(root.resolve("coarse-v1"),128L*1024*1024);writes.watch(opened);complete(()->{files=opened;if(early!=null){var p=early;early=null;receive(p.offer(),p.preview());}});});
    }
    void offer(Packets.CoarseOffer offer){offer(offer,false);}
    void offer(Packets.CoarseOffer offer,boolean preview){
        if(closed||!world.nonce().equals(offer.nonce())||offer.transfer()<=newest)return;
        newest=offer.transfer();if(incoming!=null)reject(incoming);early=null;baker.cancelPreparation();
        if(outside(offer)||preview&&!previewEnabled()){receipt(offer,2);return;}if(files==null){early=new Early(offer,preview);return;}receive(offer,preview);
    }
    private void receive(Packets.CoarseOffer offer,boolean preview){
        var lease=window.acquire(offer.wireBytes());if(lease==null){receipt(offer,2);return;}
        var in=new Incoming(offer,lease,preview);incoming=in;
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
            }else complete(()->{if(incoming==in){in.bytes=new byte[offer.wireBytes()];receipt(offer,0);}});
        });
    }
    void fragment(Packets.CoarseFragment part){
        var in=incoming;if(closed||in==null||!world.nonce().equals(part.nonce())||in.offer.transfer()!=part.transfer()||in.bytes==null)return;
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
        complete(()->{if(incoming==in){in.column=column;in.section=column.grid().highestOccupiedSection();in.first=in.section;in.remaining=column.grid().height/16;in.resource=resource;}});
    }
    void unknown(Packets.CoarseUnknown value){if(!closed&&world.nonce().equals(value.nonce()))unknown++;}
    void frame(){
        if(closed)return;var mc=Minecraft.getInstance();
        if(mc.level!=level||mc.getConnection()!=connection){close();return;}
        for(int i=0;i<16;i++){var done=completions.poll();if(done==null)break;done.run();}
        if(!ResourceCacheIdentity.current().equals(resource)){
            // Completed representative nodes have no native facts to rebake from. Renew
            // the demand too, so the server reoffers them and the local raw cache can replay.
            replayNeeded=true;
            resource=ResourceCacheIdentity.current();baker.cancelPreparation();baker=new TerrainRebaker(level);
            if(incoming!=null){reject(incoming);return;}
        }
        var in=incoming;if(in==null)return;if(outside(in.offer)||in.preview&&!previewEnabled()){reject(in);return;}
        if(in.busy||in.column==null)return;
        if(in.remaining==0){receipt(in.offer,1);incoming=null;in.lease.close();if(in.preview)previewApplied++;else appliedNodes++;return;}
        if(in.tile!=null){
            var key=new LodNodeKey(in.offer.level(),in.offer.x(),in.section,in.offer.z());
            var batch=new RemoteCoarseBatch(in.resource,in.offer.revision(),in.offer.hash(),Map.of(key,in.tile));in.busy=true;
            (in.preview?FarFieldRemoteAccess.offerPreview(session,batch):FarFieldRemoteAccess.offerCoarse(session,batch)).whenComplete((result,error)->complete(()->{
                if(incoming!=in)return;in.busy=false;
                if(error!=null){errors++;FarFieldServer.LOGGER.warn("Coarse import failed",error);reject(in);return;}
                switch(result.status()){
                    case COMMITTED,LOCAL_PRIORITY -> {sections++;in.tile=null;in.facts=null;in.remaining--;in.section--;
                        if(in.section<in.column.grid().minY/16)in.section=(in.column.grid().minY+in.column.grid().height)/16-1;}
                    case STALE_SESSION,UNAVAILABLE -> reject(in);
                    default -> { /* Keep the single bounded slot; no wire acknowledgement yet. */ }
                }
            }));return;
        }
        if(in.facts==null){
            in.busy=true;submit(in,()->{
                var grid=in.column.grid();int section=in.section;
                var facts=FactsAssembler.assemble(new LodNodeKey(0,grid.x,section,grid.z),grid.minY,grid.height,grid.sky,new FactsAssembler.Source(){
                    private boolean inside(int x,int z){return x>>4==grid.x&&z>>4==grid.z;}
                    public String blockState(int x,int y,int z){return inside(x,z)?grid.block(x,y,z):null;}
                    public String biome(int x,int y,int z){return inside(x,z)?grid.biome(x>>2,y>>2,z>>2):null;}
                    public int light(int x,int y,int z,boolean sky){return inside(x,z)?grid.light(x,y,z,sky):0;}
                });complete(()->{if(incoming==in){in.facts=facts;in.busy=false;}});
            });return;
        }
        try{
            var prepared=baker.prepareCoarse(in.facts,1<<in.offer.level());if(prepared==null)return;
            if(prepared.estimatedWorkBytes()>48L*1024*1024)throw new IllegalStateException("Coarse bake exceeds work reservation");
            in.busy=true;
            IoAction bake=()->{var tile=rescale(prepared.bake(),in.offer.level());complete(()->{if(incoming==in){in.tile=tile;in.busy=false;}});};
            if(prepared.backgroundSafe())submit(in,bake);else bake.run();
        }catch(Exception error){errors++;FarFieldServer.LOGGER.warn("Cannot bake representative terrain",error);reject(in);}
    }
    /** Only channels are rescaled. Native-detail coordinates may never be multiplied into fabricated blocks. */
    static VoxelTile rescale(VoxelTile tile,int level){
        int scale=1<<level;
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
    void retire(long id){if(early!=null&&early.offer().transfer()==id)early=null;if(incoming!=null&&incoming.offer.transfer()==id)reject(incoming);}
    private void reject(Incoming in){in.cancelled=true;if(incoming==in){receipt(in.offer,2);incoming=null;in.bytes=null;in.lease.close();baker.cancelPreparation();}}
    private void complete(Runnable work){if(!closed)completions.add(()->{if(!closed)work.run();});}
    private void submit(Incoming in,IoAction action){
        var held=in==null?null:in.lease.retain();
        try{worker.execute(()->{try{if(closed||in!=null&&in.cancelled)return;action.run();}
            catch(Exception error){complete(()->{errors++;FarFieldServer.LOGGER.warn("Coarse receive failed",error);if(in!=null)reject(in);else close();});}
            finally{if(held!=null)held.close();}});}
        catch(RejectedExecutionException full){if(held!=null)held.close();if(in!=null)reject(in);else close();}
    }
    String status(){return "previewApplied="+previewApplied+", coarseBytes="+bytes+", coarseCacheHits="+cacheHits+", coarseSections="+sections+", coarseUnknown="+unknown+", coarseErrors="+errors+", coarsePending="+(incoming!=null);}
    boolean needsReplay(){return replayNeeded;}
    long appliedNodes(){return appliedNodes;}
    @Override public void close(){closed=true;if(incoming!=null)reject(incoming);early=null;baker.cancelPreparation();worker.shutdown();completions.clear();}
    private interface IoAction{void run()throws Exception;}
    private static final class Incoming {
        final Packets.CoarseOffer offer;final TransferBudget.Lease lease;final boolean preview;ColumnFiles cache;volatile boolean cancelled;byte[] bytes;int offset,section,first,remaining;
        boolean busy;CoarseColumn column;WorldSectionFacts facts;VoxelTile tile;String resource;
        Incoming(Packets.CoarseOffer offer,TransferBudget.Lease lease,boolean preview){this.offer=offer;this.lease=lease;this.preview=preview;}
    }
}
