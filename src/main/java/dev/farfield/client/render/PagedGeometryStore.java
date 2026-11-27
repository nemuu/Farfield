package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.farfield.mixin.FrontendDeviceAccessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCopy;

/** Four bound slabs per bank, immutable per-frame page tables and fence-delayed range recycling. */
final class PagedGeometryStore implements AutoCloseable {
    static final int SLABS=4;
    private static final boolean LAYER_BANKS=!Boolean.getBoolean("farfield.disableLayerBanks");
    final class Bank {
        final GeometryPageTable table;
        final GpuBuffer[] slabs=new GpuBuffer[SLABS];
        final Map<GpuBuffer,SceneList<GeometryPageTable.Page>> uploaded=new IdentityHashMap<>();
        PersistentRingBuffer mappings;
        boolean used;
        boolean draining;
        final int capacity;
        final int slabBytes;
        final int affinity;
        final GeometryTailTrim tailTrim=new GeometryTailTrim();
        Bank(int bytes,int slabBytes){this(bytes,slabBytes,0);}
        Bank(int bytes,int slabBytes,int affinity){capacity=bytes;this.slabBytes=slabBytes;this.affinity=affinity;table=new GeometryPageTable(bytes);}
        GpuBuffer buffer(int slot){
            if(slabs[slot]==null){
                if(RenderSystem.getDevice() instanceof FrontendDeviceAccessor access&&access.farfield$backend() instanceof VulkanDevice vd){
                    VulkanBda.isEnabled(vd);
                }
                slabs[slot]=RenderSystem.getDevice().createBuffer(()->"FarField paged geometry",
                        GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER|GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC,slabBytes);
            }
            return slabs[slot];
        }
        GpuBuffer token(){return buffer(0);}
        void uploadMappings(){
            SceneList<GeometryPageTable.Page> now=table.pages();int bytes=Math.max(16,now.size()*16);
            if(mappings==null||mappings.size()<bytes){
                if(mappings!=null){mappings.close();mappings=null;}int capacity=4096;while(capacity<bytes)capacity*=2;
                mappings=new PersistentRingBuffer(()->"FarField geometry page mapping",GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER|GpuBuffer.USAGE_MAP_WRITE,capacity);uploaded.clear();
            }
            GpuBuffer current=mappings.currentBuffer();var before=uploaded.get(current);
            if(before==now){used=true;return;}
            SceneList<GeometryPageTable.Page> prevList=before==null?SceneList.empty():before;
            int pagesPerSlab=slabBytes/GeometryPageTable.PAGE_BYTES;
            if(current instanceof VulkanVisibility.NativeBuffer nb&&nb.mappedAddress()!=0L){
                long addr=nb.mappedAddress();
                if(before==null){MemoryUtil.memSet(addr,0,bytes);mappingWrittenBytes+=bytes;}
                now.changesFrom(prevList,index->{var page=now.get(index);long at=addr+(long)index*16L;
                    mappingWrittenBytes+=16;
                    if(page==null){MemoryUtil.memPutLong(at,0L);MemoryUtil.memPutLong(at+8L,0L);return;}
                    int phys=page.physical();
                    MemoryUtil.memPutInt(at,phys/pagesPerSlab);
                    MemoryUtil.memPutInt(at+4L,(phys%pagesPerSlab)*GeometryPageTable.PAGE_BYTES/4);
                    MemoryUtil.memPutInt(at+8L,page.generation());
                    MemoryUtil.memPutInt(at+12L,1);
                });
            } else try(var mapped=current.slice(0,bytes).map(false,true)){
                ByteBuffer out=mapped.data().order(ByteOrder.nativeOrder());
                if(before==null){for(int i=0;i<bytes;i+=4)out.putInt(i,0);mappingWrittenBytes+=bytes;}
                now.changesFrom(prevList,index->{var page=now.get(index);int at=index*16;
                    mappingWrittenBytes+=16;
                    out.putInt(at,page==null?0:page.physical()/pagesPerSlab);
                    out.putInt(at+4,page==null?0:(page.physical()%pagesPerSlab)*GeometryPageTable.PAGE_BYTES/4);
                    out.putInt(at+8,page==null?0:page.generation());out.putInt(at+12,page==null?0:1);
                });
            }
            uploaded.put(current,now);used=true;
        }
    }
    record Allocation(Bank bank,GeometryPageTable.Range range){}
    static int instanceAddress(Allocation allocation){
        int offset=allocation.range.offset(),bytes=allocation.range.bytes();
        if(!GeometryInstanceAddress.ENABLED||bytes>GeometryPageTable.PAGE_BYTES-(offset&(GeometryPageTable.PAGE_BYTES-1)))return offset/4;
        int physical=allocation.bank.table.pages().get(offset/GeometryPageTable.PAGE_BYTES).physical();
        return GeometryInstanceAddress.encode(offset,bytes,physical,allocation.bank.slabBytes);
    }
    private record Retirement(GpuFence fence,long submitIndex,List<Allocation> allocations,List<Runnable> moves){}
    private VulkanCommandEncoder cachedEncoder;
    private VulkanCommandEncoder vulkanEncoder(){
        if(cachedEncoder==null
                &&RenderSystem.getDevice() instanceof FrontendDeviceAccessor access
                &&access.farfield$backend() instanceof VulkanDevice vulkanDevice){
            cachedEncoder=vulkanDevice.createCommandEncoder();
        }
        return cachedEncoder;
    }
    private final List<Bank> banks=new ArrayList<>();
    private final Map<GpuBuffer,Bank> tokens=new IdentityHashMap<>();
    private GeometryAddressIndex.Snapshot addressSnapshot=new GeometryAddressIndex.Snapshot(Map.of());
    private final List<Allocation> pending=new ArrayList<>();
    private final List<Runnable> pendingMoves=new ArrayList<>();
    private final ArrayDeque<Retirement> retired=new ArrayDeque<>();
    private GeometryCapacity capacity;
    private final int maximumSlabBytes;
    private long reservedBankBytes;
    private long trimmedBytes,layerBankFallbacks;
    private long liveBytes,pendingBytes,movedBytes,uploadedBytes,uploadCalls,binds,stagingPeakBytes,mappingWrittenBytes;
    private RenderPass boundPass;
    private GpuBuffer boundToken;
    private boolean batching;
    private long[] queuedDstBuffers=new long[128],queuedSrcOffsets=new long[128],queuedDstOffsets=new long[128],queuedSizes=new long[128];
    private int queuedCopyCount;
    private long[] uniqueDstScratch=new long[16];

    PagedGeometryStore(long budget,int maximumSlabBytes){
        capacity=GeometryCapacity.create(budget,maximumSlabBytes);
        this.maximumSlabBytes=maximumSlabBytes;
    }
    boolean setBudget(long bytes){
        var next=GeometryCapacity.create(bytes,maximumSlabBytes);
        boolean repack=bytes<capacity.budgetBytes()||next.slabBytes()!=capacity.slabBytes();
        if(repack){
            // Existing bindings remain valid while the renderer copies the retained cut in bounded steps.
            for(Bank bank:banks)bank.draining=true;
            reservedBankBytes=0;
        }
        // Growing after a shrink must restore large banks as well as the byte cap;
        // retaining tiny slabs permanently multiplies draw batches and descriptor binds.
        capacity=next;
        return repack;
    }
    boolean migrationRequired(Allocation allocation){return allocation.bank.draining;}
    void beginBatch(){if(!batching){poll();batching=true;}}
    void endBatch(){batching=false;}
    Allocation allocate(int bytes){return allocate(bytes,0);}
    Allocation allocate(int bytes,int layerMask){
        if(!batching){
            poll();
            return allocateInternal(bytes,layerMask);
        }
        Allocation alloc=allocateInternal(bytes,layerMask);
        if(alloc!=null)return alloc;
        poll();
        return allocateInternal(bytes,layerMask);
    }
    private Allocation allocateInternal(int bytes,int layerMask){
        int affinity=!LAYER_BANKS||layerMask==0?0:layerMask==2?2:1;
        long current=0;for(Bank bank:banks)if(!bank.draining)current+=bank.table.usedBytes();
        if(current+bytes>capacity.dataBytes())return null;
        for(Bank bank:banks)if(!bank.draining&&(affinity==0||bank.affinity==affinity)){var range=bank.table.allocate(bytes);if(range!=null){liveBytes+=bytes;return new Allocation(bank,range);}}
        int bankBytes=capacity.nextBankBytes(reservedBankBytes);
        if(bankBytes<bytes){
            // Affinity is a performance hint. Spare holes remain usable at the budget boundary.
            for(Bank bank:banks)if(!bank.draining){var range=bank.table.allocate(bytes);if(range!=null){layerBankFallbacks++;liveBytes+=bytes;return new Allocation(bank,range);}}
            return null;
        }
        Bank bank=new Bank(bankBytes,capacity.slabBytes(),affinity);var range=bank.table.allocate(bytes);if(range==null)return null;
        GpuBuffer token=bank.token();
        banks.add(bank);reservedBankBytes+=bankBytes;tokens.put(token,bank);liveBytes+=bytes;return new Allocation(bank,range);
    }
    void write(Allocation allocation,ByteBuffer data){
        int slabBytes=allocation.bank.slabBytes;
        int source=data.position(),left=data.remaining(),offset=allocation.range.offset();
        stagingPeakBytes=Math.max(stagingPeakBytes,left);
        if(left!=allocation.range.bytes())throw new IllegalArgumentException("Geometry upload length mismatch");
        while(left>0){int page=offset/GeometryPageTable.PAGE_BYTES,inPage=offset%GeometryPageTable.PAGE_BYTES;
            int n=Math.min(left,GeometryPageTable.PAGE_BYTES-inPage),physical=allocation.bank.table.pages().get(page).physical();
            int slab=physical/(slabBytes/GeometryPageTable.PAGE_BYTES),at=(physical%(slabBytes/GeometryPageTable.PAGE_BYTES))*GeometryPageTable.PAGE_BYTES+inPage;
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(allocation.bank.buffer(slab).slice(at,n),data.slice(source,n));
            offset+=n;source+=n;left-=n;uploadedBytes+=n;uploadCalls++;
        }
    }
    boolean hasQueuedCopies(){return queuedCopyCount>0;}
    void discardQueuedCopies(){queuedCopyCount=0;}
    void queueCopyFromBuffer(VulkanVisibility.NativeBuffer src,long srcOffset,Allocation dst){
        int left=dst.range.bytes(),offset=dst.range.offset(),slabBytes=dst.bank.slabBytes;
        if(srcOffset<0||srcOffset+left>src.size())throw new IllegalArgumentException("GPU geometry copy out of bounds");
        long copied=0;
        while(left>0){
            int page=offset/GeometryPageTable.PAGE_BYTES,inPage=offset%GeometryPageTable.PAGE_BYTES;
            int n=Math.min(left,GeometryPageTable.PAGE_BYTES-inPage),physical=dst.bank.table.pages().get(page).physical();
            int slab=physical/(slabBytes/GeometryPageTable.PAGE_BYTES),at=(physical%(slabBytes/GeometryPageTable.PAGE_BYTES))*GeometryPageTable.PAGE_BYTES+inPage;
            long dstVk=((com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer)dst.bank.buffer(slab)).vkBuffer();
            if(queuedCopyCount==queuedDstBuffers.length){
                int nextCap=queuedDstBuffers.length*2;
                queuedDstBuffers=Arrays.copyOf(queuedDstBuffers,nextCap);
                queuedSrcOffsets=Arrays.copyOf(queuedSrcOffsets,nextCap);
                queuedDstOffsets=Arrays.copyOf(queuedDstOffsets,nextCap);
                queuedSizes=Arrays.copyOf(queuedSizes,nextCap);
            }
            queuedDstBuffers[queuedCopyCount]=dstVk;
            queuedSrcOffsets[queuedCopyCount]=srcOffset+copied;
            queuedDstOffsets[queuedCopyCount]=at;
            queuedSizes[queuedCopyCount]=n;
            queuedCopyCount++;
            offset+=n;copied+=n;left-=n;uploadedBytes+=n;uploadCalls++;
        }
    }
    void flushCopies(org.lwjgl.vulkan.VkCommandBuffer cmd,VulkanVisibility.NativeBuffer src,org.lwjgl.system.MemoryStack stack){
        if(queuedCopyCount==0)return;
        try{
            long srcVk=src.vkBuffer();
            int uniqueCount=0;
            for(int i=0;i<queuedCopyCount;i++){
                long dstVk=queuedDstBuffers[i];
                boolean seen=false;
                for(int u=0;u<uniqueCount;u++){if(uniqueDstScratch[u]==dstVk){seen=true;break;}}
                if(!seen){
                    if(uniqueCount==uniqueDstScratch.length)uniqueDstScratch=Arrays.copyOf(uniqueDstScratch,uniqueDstScratch.length*2);
                    uniqueDstScratch[uniqueCount++]=dstVk;
                }
            }
            for(int u=0;u<uniqueCount;u++){
                long dstVk=uniqueDstScratch[u];
                int m=0;
                for(int i=0;i<queuedCopyCount;i++)if(queuedDstBuffers[i]==dstVk)m++;
                if(m<=128){
                    try(var s=stack.push()){
                        emitCopyRegions(cmd,srcVk,dstVk,VkBufferCopy.malloc(m,s));
                    }
                }else{
                    var regions=VkBufferCopy.malloc(m);
                    try{
                        emitCopyRegions(cmd,srcVk,dstVk,regions);
                    }finally{
                        regions.free();
                    }
                }
            }
        }finally{
            queuedCopyCount=0;
        }
    }
    private void emitCopyRegions(org.lwjgl.vulkan.VkCommandBuffer cmd,long srcVk,long dstVk,VkBufferCopy.Buffer regions){
        int idx=0;
        for(int i=0;i<queuedCopyCount;i++){
            if(queuedDstBuffers[i]==dstVk){
                regions.get(idx++).srcOffset(queuedSrcOffsets[i]).dstOffset(queuedDstOffsets[i]).size(queuedSizes[i]);
            }
        }
        VK12.vkCmdCopyBuffer(cmd,srcVk,dstVk,regions);
    }
    void copyFromBuffer(org.lwjgl.vulkan.VkCommandBuffer cmd,
                        VulkanVisibility.NativeBuffer src,long srcOffset,Allocation dst,
                        org.lwjgl.system.MemoryStack stack){
        int left=dst.range.bytes(),offset=dst.range.offset(),slabBytes=dst.bank.slabBytes;
        if(srcOffset<0||srcOffset+left>src.size())throw new IllegalArgumentException("GPU geometry copy out of bounds");
        long copied = 0;
        var region = org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack);
        while (left > 0) {
            int page=offset/GeometryPageTable.PAGE_BYTES,inPage=offset%GeometryPageTable.PAGE_BYTES;
            int n=Math.min(left,GeometryPageTable.PAGE_BYTES-inPage),physical=dst.bank.table.pages().get(page).physical();
            int slab=physical/(slabBytes/GeometryPageTable.PAGE_BYTES),at=(physical%(slabBytes/GeometryPageTable.PAGE_BYTES))*GeometryPageTable.PAGE_BYTES+inPage;
            var dstBuf=(com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer)dst.bank.buffer(slab);
            region.get(0).srcOffset(srcOffset+copied).dstOffset(at).size(n);
            org.lwjgl.vulkan.VK12.vkCmdCopyBuffer(cmd,src.vkBuffer(),dstBuf.vkBuffer(),region);
            offset+=n;copied+=n;left-=n;uploadedBytes+=n;uploadCalls++;
        }
    }
    void retire(Allocation allocation){pending.add(allocation);liveBytes-=allocation.range.bytes();pendingBytes+=allocation.range.bytes();}
    void cancel(Allocation allocation){retire(allocation);}
    void prepare(){for(Bank bank:banks)bank.uploadMappings();}
    void bind(RenderPass pass,GpuBuffer token){
        if(boundPass==pass&&boundToken==token)return;
        Bank bank=tokens.get(token);if(bank==null)throw new IllegalStateException("Unknown geometry bank");
        pass.setUniform("GeometryPages",bank.mappings.currentBuffer());
        for(int i=0;i<SLABS;i++)pass.setUniform("QuadRecords"+i,bank.slabs[i]==null?bank.token():bank.slabs[i]);
        binds++;boundPass=pass;boundToken=token;
    }
    boolean resolveBankBda(VulkanDevice device,GpuBuffer token,long[] out5){
        Bank bank=tokens.get(token);
        if(bank==null||out5==null||out5.length<5)return false;
        bank.uploadMappings();
        long pages=VulkanBda.bufferAddress(device,(com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer)bank.mappings.currentBuffer());
        if(pages==0L)return false;
        out5[0]=pages;
        for(int i=0;i<SLABS;i++){
            GpuBuffer slab=bank.slabs[i]==null?bank.token():bank.slabs[i];
            long addr=VulkanBda.bufferAddress(device,(com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer)slab);
            if(addr==0L)return false;
            out5[1+i]=addr;
        }
        return true;
    }
    void resetBindings(){boundPass=null;boundToken=null;}
    void endFrame(){
        resetBindings();
        if(!pending.isEmpty()||!pendingMoves.isEmpty()){
            long submitIndex=VulkanCommandEncoderAccess.currentSubmitIndex(vulkanEncoder());
            retired.add(new Retirement(RenderSystem.getDevice().createCommandEncoder().createFence(),submitIndex,List.copyOf(pending),List.copyOf(pendingMoves)));
            pending.clear();pendingMoves.clear();
        }
        for(Bank bank:banks)if(bank.used){bank.mappings.rotate();bank.used=false;}
    }
    void poll(){
        long completed=retired.isEmpty()?-1L:VulkanCommandEncoderAccess.completedSubmitIndex(vulkanEncoder());
        while(!retired.isEmpty()){
            var head=retired.peek();
            if(retired.size()<8&&VulkanVisibility.shouldSkipFencePoll(false,head.submitIndex(),completed))break;
            if(!head.fence().awaitCompletion(0))break;
            var item=retired.remove();item.fence().close();
            for(var allocation:item.allocations()){allocation.bank.table.release(allocation.range);pendingBytes-=allocation.range.bytes();}
            item.moves().forEach(Runnable::run);
        }
        long now=System.nanoTime();
        for(var iterator=banks.iterator();iterator.hasNext();) {
            Bank bank=iterator.next();
            if(bank.table.usedBytes()!=0||bank.table.retiredPages()!=0){
                int needed=Math.max(1,(bank.table.physicalHighWater()*GeometryPageTable.PAGE_BYTES+bank.slabBytes-1)/bank.slabBytes);
                int allocated=SLABS;while(allocated>0&&bank.slabs[allocated-1]==null)allocated--;
                if(bank.tailTrim.ready(needed,allocated,now))trim(bank);
                continue;
            }
            tokens.remove(bank.slabs[0]);
            for(var slab:bank.slabs)if(slab!=null)slab.close();
            if(bank.mappings!=null)bank.mappings.close();
            if(!bank.draining)reservedBankBytes-=bank.capacity;
            iterator.remove();
        }
    }
    /** Lossless GPU copies keep the current material IDs; neither decoding nor re-encoding is needed. */
    void copy(Allocation from,Allocation to) {
        if(from.range.bytes()!=to.range.bytes())throw new IllegalArgumentException("Geometry copy size mismatch");
        int source=from.range.offset(),target=to.range.offset(),left=from.range.bytes();
        while(left>0) {
            int n=Math.min(left,GeometryPageTable.PAGE_BYTES-Math.max(source%GeometryPageTable.PAGE_BYTES,target%GeometryPageTable.PAGE_BYTES));
            var a=from.bank;var b=to.bank;
            int ap=a.table.pages().get(source/GeometryPageTable.PAGE_BYTES).physical()*GeometryPageTable.PAGE_BYTES+source%GeometryPageTable.PAGE_BYTES;
            int bp=b.table.pages().get(target/GeometryPageTable.PAGE_BYTES).physical()*GeometryPageTable.PAGE_BYTES+target%GeometryPageTable.PAGE_BYTES;
            RenderSystem.getDevice().createCommandEncoder().copyToBuffer(a.buffer(ap/a.slabBytes).slice(ap%a.slabBytes,n),b.buffer(bp/b.slabBytes).slice(bp%b.slabBytes,n));
            source+=n;target+=n;left-=n;movedBytes+=n;
        }
    }
    /** At most one page, and only when it can evacuate the final slab; caller shares its upload budget. */
    int compact(int byteBudget){
        poll();if(byteBudget<GeometryPageTable.PAGE_BYTES)return 0;
        for(Bank bank:banks){
            int slabBytes=bank.slabBytes;
            int high=bank.table.physicalHighWater(),perSlab=slabBytes/GeometryPageTable.PAGE_BYTES;
            if(high<=perSlab||bank.table.retiredPages()!=0)continue;
            var move=bank.table.beginMove((high-1)/perSlab*perSlab);if(move==null)continue;
            try {
            RenderSystem.getDevice().createCommandEncoder().copyToBuffer(
                    bank.buffer(move.from()/perSlab).slice((move.from()%perSlab)*GeometryPageTable.PAGE_BYTES,GeometryPageTable.PAGE_BYTES),
                    bank.buffer(move.to()/perSlab).slice((move.to()%perSlab)*GeometryPageTable.PAGE_BYTES,GeometryPageTable.PAGE_BYTES));
            } catch(RuntimeException failure) {bank.table.cancelMove(move);throw failure;}
            bank.table.publishMove(move);pendingMoves.add(()->bank.table.finishMove(move));
            movedBytes+=GeometryPageTable.PAGE_BYTES;return GeometryPageTable.PAGE_BYTES;
        }
        return 0;
    }
    private void trim(Bank bank){int needed=(bank.table.physicalHighWater()*GeometryPageTable.PAGE_BYTES+bank.slabBytes-1)/bank.slabBytes;
        for(int i=Math.max(1,needed);i<SLABS;i++)if(bank.slabs[i]!=null){trimmedBytes+=bank.slabs[i].size();bank.slabs[i].close();bank.slabs[i]=null;}
    }
    long allocatedBytes(){long bytes=0;for(Bank b:banks)for(var slab:b.slabs)if(slab!=null)bytes+=slab.size();return bytes;}
    long liveBytes(){return liveBytes;}
    long dataCapacityBytes(){return capacity.dataBytes();}
    long retiredBytes(){return pendingBytes;}
    long mappedBytes(){return banks.stream().mapToLong(b->(long)b.table.allocatedPages()*GeometryPageTable.PAGE_BYTES).sum();}
    long mappingBytes(){return banks.stream().mapToLong(b->b.mappings==null?0:b.mappings.size()*3L).sum();}
    long movedBytes(){return movedBytes;}
    long layerBankFallbacks(){return layerBankFallbacks;}
    int translucentBanks(){int count=0;for(Bank bank:banks)if(bank.affinity==2)count++;return count;}
    GeometryAddressIndex.Snapshot addressSnapshot(){
        boolean same=addressSnapshot.banks()==banks.size();
        if(same)for(Bank bank:banks)if(!addressSnapshot.matches(bank,bank.table.pages())){same=false;break;}
        if(same)return addressSnapshot;
        var pages=new IdentityHashMap<Object,SceneList<GeometryPageTable.Page>>();
        for(Bank bank:banks)pages.put(bank,bank.table.pages());
        return addressSnapshot=new GeometryAddressIndex.Snapshot(pages);
    }
    long trimmedBytes(){return trimmedBytes;}
    long uploadCalls(){return uploadCalls;}
    long binds(){return binds;}
    long uploadedBytes(){return uploadedBytes;}
    long stagingPeakBytes(){return stagingPeakBytes;}
    long mappingWrittenBytes(){return mappingWrittenBytes;}
    int bankCount(){return banks.size();}
    long transitionBytes(){long bytes=0;for(Bank bank:banks)if(bank.draining)for(var slab:bank.slabs)if(slab!=null)bytes+=slab.size();return bytes;}
    @Override public void close(){
        queuedCopyCount=0;batching=false;
        for(var item:retired)item.fence.close();retired.clear();pending.clear();pendingMoves.clear();
        for(Bank bank:banks){for(var slab:bank.slabs)if(slab!=null)slab.close();if(bank.mappings!=null)bank.mappings.close();}
        banks.clear();tokens.clear();reservedBankBytes=0;
    }
}
