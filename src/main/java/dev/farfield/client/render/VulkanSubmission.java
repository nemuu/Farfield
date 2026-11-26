package dev.farfield.client.render;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.vulkan.*;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import dev.farfield.FarField;
import dev.farfield.mixin.VulkanDeviceAccessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;
import static dev.farfield.client.render.VulkanVisibility.*;

/** Current-frame command generation. All buffers share the visibility slot's retirement fence. */
public final class VulkanSubmission implements AutoCloseable {
    public static final FeatureSet PRECISE_KEYS = new FeatureSet("FarField precise command keys", Set.of(),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT,"shaderFloat64")));
    private static final int SORT_MINIMUM = Math.max(1,Integer.getInteger("farfield.gpuSortMinimum",256));
    static final int MAXIMUM_PARTS=1_048_576;
    private static final long SLOT_BUDGET=128L*1024*1024; // scales lazily by capacity; avoids CPU shadow fallback on 256-chunk worlds
    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;
    private final boolean indirectCount;
    private final int maxDraws;
    private final ComputePipeline keys,merge,gather,shadow;
    private long sorts,merges,shadowDispatches,metadataBytes;
    private long shadowReuses,validatedSorts,validatedCommands;
    private long allocatedBytes,budgetFallbacks;
    private final boolean validate=Boolean.getBoolean("farfield.validateGpuSubmissions");
    record Caster(double minX,double minY,double minZ,double maxX,double maxY,double maxZ) {}

    static VulkanSubmission create(VulkanDevice device,boolean count,int maxDraws) {
        if(Boolean.getBoolean("farfield.disableGpuSubmissions"))return null;
        if(!((VulkanDeviceAccessor)device).farfield$enabledFeatures().contains(PRECISE_KEYS))return null;
        try(var stack=MemoryStack.stackPush()) {
            var properties=VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(),properties);
            if(properties.limits().maxComputeWorkGroupInvocations()<256
                    ||properties.limits().maxComputeWorkGroupSize(0)<256)return null;
        }
        try{return new VulkanSubmission(device,count,maxDraws);}
        catch(RuntimeException failure){FarField.LOGGER.warn("FarField GPU command generation unavailable; retaining CPU commands",failure);return null;}
    }
    private VulkanSubmission(VulkanDevice device,boolean count,int maxDraws) {
        this.device=device;encoder=device.createCommandEncoder();indirectCount=count;this.maxDraws=maxDraws;
        List<ComputePipeline> built=new ArrayList<>();
        try {
            keys=add(built,"translucent_keys.comp",4,72);
            merge=add(built,"translucent_merge.comp",2,8);
            gather=add(built,"translucent_commands.comp",3,4);
            shadow=add(built,"shadow_commands.comp",4,72);
        }catch(RuntimeException|Error failure){built.forEach(ComputePipeline::destroy);throw failure;}
    }
    private ComputePipeline add(List<ComputePipeline> built,String name,int bindings,int bytes) {
        int[] types=new int[bindings];java.util.Arrays.fill(types,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
        var p=new ComputePipeline(device,name,types,bytes);built.add(p);return p;
    }
    static boolean sortSize(int count){return count>=SORT_MINIMUM && count<=MAXIMUM_PARTS;}
    static boolean finite(Matrix4f v,double x,double y,double z) {
        return Double.isFinite(x)&&Double.isFinite(y)&&Double.isFinite(z)&&Float.isFinite(v.m02())
                &&Float.isFinite(v.m12())&&Float.isFinite(v.m22())&&Float.isFinite(v.m32());
    }
    final class Slot implements AutoCloseable {
        NativeBuffer centers,keyA,keyB,sorted,sortCount,casters,shadowCommands,shadowCounts;
        byte[] centerVersion;
        SceneList<Caster> casterVersion;
        int sortCapacity,shadowCapacity,batchCapacity;
        boolean used;
        AABB shadowBounds;
        float shadowExclusion;
        double shadowCameraX,shadowCameraZ;
        long shadowCandidateVersion=-1;
        NativeBuffer readSource,readSorted,readCount;
        byte[] checkCenters;
        int checkCount;
        double checkX,checkY,checkZ;
        Matrix4f checkView;
        boolean closed;
        long bytes(){return sortCapacity*80L+(sortCapacity==0?0:4)+shadowCapacity*80L+batchCapacity*4L;}
        void ensureSort(int count) {
            if(count<=sortCapacity&&centers!=null)return;
            for(var b:new NativeBuffer[]{centers,keyA,keyB,sorted,sortCount})if(b!=null)b.close();
            centers=keyA=keyB=sorted=sortCount=null;
            allocatedBytes-=sortCapacity*80L+(sortCapacity==0?0:4);
            sortCapacity=0;centerVersion=null;
            int nextCap=capacity(count);
            try{
                centers=host(nextCap*32L);keyA=storage(nextCap*16L);keyB=storage(nextCap*16L);
                sorted=storage(nextCap*16L);sortCount=storage(4);
                sortCapacity=nextCap;
                allocatedBytes+=nextCap*80L+4;
            }catch(RuntimeException|Error failure){
                for(var b:new NativeBuffer[]{centers,keyA,keyB,sorted,sortCount})if(b!=null)b.close();
                centers=keyA=keyB=sorted=sortCount=null;
                throw failure;
            }
        }
        void ensureShadow(int count,int batches) {
            if(count<=shadowCapacity&&batches<=batchCapacity&&casters!=null)return;
            for(var b:new NativeBuffer[]{casters,shadowCommands,shadowCounts})if(b!=null)b.close();
            casters=shadowCommands=shadowCounts=null;
            allocatedBytes-=shadowCapacity*80L+batchCapacity*4L;
            shadowCapacity=0;batchCapacity=0;casterVersion=null;shadowBounds=null;
            int nextShadow=capacity(count),nextBatches=capacity(batches);
            try{
                casters=host(nextShadow*64L);shadowCommands=storage(nextShadow*16L);shadowCounts=storage(nextBatches*4L);
                shadowCapacity=nextShadow;batchCapacity=nextBatches;
                allocatedBytes+=nextShadow*80L+nextBatches*4L;
            }catch(RuntimeException|Error failure){
                for(var b:new NativeBuffer[]{casters,shadowCommands,shadowCounts})if(b!=null)b.close();
                casters=shadowCommands=shadowCounts=null;
                throw failure;
            }
        }
        @Override public void close(){if(closed)return;closed=true;allocatedBytes-=bytes();for(var b:new NativeBuffer[]{centers,keyA,keyB,sorted,sortCount,casters,shadowCommands,shadowCounts,readSource,readSorted,readCount})if(b!=null)b.close();centers=keyA=keyB=sorted=sortCount=casters=shadowCommands=shadowCounts=readSource=readSorted=readCount=null;sortCapacity=shadowCapacity=batchCapacity=0;}
    }
    private static int capacity(int n){return Math.max(256,Integer.highestOneBit(Math.max(1,n-1))<<1);}
    private NativeBuffer host(long bytes){return NativeBuffer.create(device,bytes,GpuBuffer.USAGE_MAP_WRITE,true);}
    private NativeBuffer storage(long bytes){return NativeBuffer.create(device,bytes,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);}
    Slot slot(){return new Slot();}
    private void upload(NativeBuffer buffer,byte[] data){try(var map=buffer.map(0,data.length,false,true)){map.data().put(data);}metadataBytes+=data.length;}

    boolean sort(Slot slot,NativeBuffer commands,byte[] centers,int count,Matrix4f view,double x,double y,double z,VulkanGpuTimings.Ticket timing) {
        if(Math.max(slot.sortCapacity,capacity(count))*80L+4+slot.shadowCapacity*80L+slot.batchCapacity*4L>SLOT_BUDGET){budgetFallbacks++;return false;}
        slot.ensureSort(count);
        if(slot.centerVersion!=centers){upload(slot.centers,centers);slot.centerVersion=centers;}
        VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
        try(var stack=MemoryStack.stackPush()) {
            begin(command,stack);
            vkCmdFillBuffer(command,slot.sortCount.vkBuffer(),0,4,0);transferReady(command,stack);
            if(timing!=null)timing.beginCompute(command,VulkanGpuTimings.Stage.TRANSLUCENT_SORT);
            bind(command,keys,stack,slot.centers,commands,slot.keyA,slot.sortCount);
            ByteBuffer push=stack.malloc(72).order(ByteOrder.nativeOrder());
            push.putDouble(x).putDouble(y).putDouble(z).putDouble(0)
                    .putDouble(view.m02()).putDouble(view.m12()).putDouble(view.m22()).putDouble(view.m32()).putInt(count).putInt(0).flip();
            vkCmdPushConstants(command,keys.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
            dispatch(command,(count+255)/256);computeReady(command,stack);
            NativeBuffer source=slot.keyA,destination=slot.keyB;
            for(int run=256;run<count;run*=2) {
                bind(command,merge,stack,source,destination);
                vkCmdPushConstants(command,merge.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,stack.ints(count,run));
                dispatch(command,(count+63)/64);computeReady(command,stack);
                var swap=source;source=destination;destination=swap;merges++;
            }
            if(timing!=null){timing.endCompute(command,VulkanGpuTimings.Stage.TRANSLUCENT_SORT);timing.beginCompute(command,VulkanGpuTimings.Stage.ORDERED_GATHER);}
            bind(command,gather,stack,source,commands,slot.sorted);
            vkCmdPushConstants(command,gather.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,stack.ints(count));
            dispatch(command,(count+63)/64);drawReady(command,stack);
            if(timing!=null)timing.endCompute(command,VulkanGpuTimings.Stage.ORDERED_GATHER);
            if(validate&&(sorts<96||sorts%251==0)) {
                slot.readSource=readback(slot.readSource,commands.size());slot.readSorted=readback(slot.readSorted,count*16L);
                slot.readCount=readback(slot.readCount,4);
                barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT,stack);
                copy(command,commands,slot.readSource,commands.size(),stack);copy(command,slot.sorted,slot.readSorted,count*16L,stack);copy(command,slot.sortCount,slot.readCount,4,stack);
                barrier(command,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,VK_PIPELINE_STAGE_HOST_BIT,VK_ACCESS_HOST_READ_BIT,stack);
                slot.checkCenters=centers;slot.checkCount=count;slot.checkView=new Matrix4f(view);slot.checkX=x;slot.checkY=y;slot.checkZ=z;
            }
            if(shared==null)check(vkEndCommandBuffer(command),"finish transparent sort");
        }
        if(shared==null)encoder.execute(command);
        slot.used=true;sorts++;return true;
    }
    /** {@code exclusion}: casters whose horizontal extent lies within this radius of the camera are skipped (0 = none). */
    boolean shadow(Slot slot,NativeBuffer candidates,long candidateVersion,SceneList<Caster> casters,int count,int batches,AABB bounds,
                   double cameraX,double cameraZ,float exclusion,VulkanGpuTimings.Ticket timing) {
        if(Math.max(slot.shadowCapacity,capacity(count))*80L+Math.max(slot.batchCapacity,capacity(batches))*4L+slot.sortCapacity*80L+4>SLOT_BUDGET){budgetFallbacks++;return false;}
        slot.ensureShadow(count,batches);
        if(slot.casterVersion==casters&&slot.shadowCandidateVersion==candidateVersion&&bounds.equals(slot.shadowBounds)
                &&(exclusion==0?slot.shadowExclusion==0:slot.shadowExclusion==exclusion&&slot.shadowCameraX==cameraX&&slot.shadowCameraZ==cameraZ)){slot.used=true;shadowReuses++;return true;}
        if(slot.casterVersion!=casters) {
            // A fenced slot may lag several publications. Persistent-tree differences
            // include removals and avoid uploading the whole world for one changed tile.
            BitSet dirty=new BitSet();casters.changesFrom(slot.casterVersion==null?SceneList.empty():slot.casterVersion,dirty::set);
            try(var mapped=slot.casters.map(0,slot.casters.size(),false,true)) {
                ByteBuffer b=mapped.data().order(ByteOrder.nativeOrder());
                if(slot.casterVersion==null){org.lwjgl.system.MemoryUtil.memSet(b,0);metadataBytes+=b.remaining();}
                for(int i=dirty.nextSetBit(0);i>=0&&i<slot.shadowCapacity;i=dirty.nextSetBit(i+1)) {
                    Caster c=i<casters.size()?casters.get(i):null;b.position(i*64);
                    if(c==null)for(int word=0;word<8;word++)b.putDouble(0);
                    else b.putDouble(c.minX).putDouble(c.minY).putDouble(c.minZ).putDouble(1)
                            .putDouble(c.maxX).putDouble(c.maxY).putDouble(c.maxZ).putDouble(0);
                    metadataBytes+=64;
                }
            }
            slot.casterVersion=casters;
        }
        VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
        try(var stack=MemoryStack.stackPush()) {
            begin(command,stack);
            vkCmdFillBuffer(command,slot.shadowCounts.vkBuffer(),0,batches*4L,0);
            // Skip zeroing shadowCommands when vkCmdDrawIndirectCount bounds draws strictly by shadowCounts.
            if(!(indirectCount&&count<=maxDraws)){
                vkCmdFillBuffer(command,slot.shadowCommands.vkBuffer(),0,count*16L,0);
            }
            transferReady(command,stack);
            if(timing!=null)timing.beginCompute(command,VulkanGpuTimings.Stage.SHADOW_COMMANDS);
            bind(command,shadow,stack,slot.casters,candidates,slot.shadowCommands,slot.shadowCounts);
            ByteBuffer push=stack.malloc(72).order(ByteOrder.nativeOrder());
            push.putDouble(bounds.minX).putDouble(bounds.minY).putDouble(bounds.minZ).putDouble(cameraX)
                    .putDouble(bounds.maxX).putDouble(bounds.maxY).putDouble(bounds.maxZ).putDouble(cameraZ).putInt(count).putFloat(exclusion).flip();
            vkCmdPushConstants(command,shadow.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
            dispatch(command,(count+63)/64);drawReady(command,stack);
            if(timing!=null)timing.endCompute(command,VulkanGpuTimings.Stage.SHADOW_COMMANDS);
            if(shared==null)check(vkEndCommandBuffer(command),"finish shadow commands");
        }
        if(shared==null)encoder.execute(command);
        slot.used=true;slot.shadowBounds=bounds;slot.shadowCandidateVersion=candidateVersion;
        slot.shadowExclusion=exclusion;slot.shadowCameraX=cameraX;slot.shadowCameraZ=cameraZ;shadowDispatches++;return true;
    }
    private NativeBuffer readback(NativeBuffer previous,long bytes) {
        if(previous!=null&&previous.size()>=bytes)return previous;
        if(previous!=null)previous.close();
        return NativeBuffer.create(device,bytes,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_MAP_READ,true);
    }
    private static void copy(VkCommandBuffer c,NativeBuffer source,NativeBuffer target,long bytes,MemoryStack s) {
        vkCmdCopyBuffer(c,source.vkBuffer(),target.vkBuffer(),VkBufferCopy.calloc(1,s).size(bytes));
    }
    /** Diagnostic only, called after the owning frame fence; never waits or reads a live slot. */
    void completed(Slot slot) {
        if(slot.checkCenters==null)return;
        ByteBuffer centers=ByteBuffer.wrap(slot.checkCenters).order(ByteOrder.nativeOrder());
        try(var src=slot.readSource.map(0,slot.readSource.size(),true,false);
            var dst=slot.readSorted.map(0,slot.checkCount*16L,true,false);var count=slot.readCount.map(0,4,true,false)) {
            int[] source=new int[(int)slot.readSource.size()/4],actual=new int[slot.checkCount*4];
            src.data().order(ByteOrder.nativeOrder()).asIntBuffer().get(source);dst.data().order(ByteOrder.nativeOrder()).asIntBuffer().get(actual);
            record Draw(int instance,double depth){}var expected=new ArrayList<Draw>();var v=slot.checkView;
            for(int i=0;i<slot.checkCount;i++) {
                int at=i*32,instance=centers.getInt(at+12);if(source[instance*4]==0||source[instance*4+1]==0)continue;
                double x=centers.getInt(at)-slot.checkX+centers.getFloat(at+16),y=centers.getInt(at+4)-slot.checkY+centers.getFloat(at+20),z=centers.getInt(at+8)-slot.checkZ+centers.getFloat(at+24);
                expected.add(new Draw(instance,-(v.m02()*x+v.m12()*y+v.m22()*z+v.m32())));
            }
            expected.sort(java.util.Comparator.comparingDouble(Draw::depth).reversed());
            if(count.data().order(ByteOrder.nativeOrder()).getInt(0)!=expected.size())throw new IllegalStateException("GPU transparent count differs from reference");
            for(int i=0;i<slot.checkCount;i++)for(int w=0;w<4;w++) {
                int want=i<expected.size()?source[expected.get(i).instance()*4+w]:0;
                if(actual[i*4+w]!=want)throw new IllegalStateException("GPU transparent order differs at "+i+", word "+w);
            }
            validatedSorts++;validatedCommands+=expected.size();
        }
        slot.checkCenters=null;slot.checkView=null;
    }
    int drawSorted(Slot slot,RenderPass pass,int count){return draw(pass,slot.sorted,slot.sortCount,0,0,count);}
    int drawShadow(Slot slot,RenderPass pass,int batch,int first,int count){return draw(pass,slot.shadowCommands,slot.shadowCounts,batch*4L,first,count);}
    private int draw(RenderPass pass,NativeBuffer commands,NativeBuffer counts,long offset,int first,int count) {
        if(indirectCount&&count<=maxDraws){VulkanIndirectCount.draw(pass,commands.slice(first*16L,count*16L),count,counts,offset);return 1;}
        int calls=0;for(int end=first+count;first<end;) {int n=Math.min(maxDraws,end-first);pass.drawIndirect(commands.slice(first*16L,n*16L),n);first+=n;calls++;}return calls;
    }
    private static void bind(VkCommandBuffer command,ComputePipeline p,MemoryStack stack,NativeBuffer... buffers) {
        vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,p.pipeline);
        var writes=VkWriteDescriptorSet.calloc(buffers.length,stack);
        for(int i=0;i<buffers.length;i++)bufferDescriptor(writes.get(i),i,buffers[i],0,buffers[i].size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,p.layout,0,writes);
    }
    private static void dispatch(VkCommandBuffer command,int groups){int x=Math.min(65535,groups);vkCmdDispatch(command,x,(groups+x-1)/x,1);}
    private static void begin(VkCommandBuffer command,MemoryStack stack) {
        // Covers repeated shadow cascades, prior visibility writes, and fenced host metadata uploads.
        barrier(command,VK_PIPELINE_STAGE_HOST_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                VK_ACCESS_HOST_WRITE_BIT|VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
    }
    private static void transferReady(VkCommandBuffer c,MemoryStack s){barrier(c,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,s);}
    private static void computeReady(VkCommandBuffer c,MemoryStack s){barrier(c,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,s);}
    private static void drawReady(VkCommandBuffer c,MemoryStack s){barrier(c,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,VK_ACCESS_INDIRECT_COMMAND_READ_BIT,s);}
    Map<String,Object> diagnostics(){return Map.of("gpuSorts",sorts,"gpuSortMergeDispatches",merges,"gpuShadowDispatches",shadowDispatches,"gpuShadowReuses",shadowReuses,"submissionMetadataBytes",metadataBytes,"gpuSortMinimum",SORT_MINIMUM,"validatedGpuSorts",validatedSorts,"validatedGpuCommands",validatedCommands,"submissionAllocatedBytes",allocatedBytes,"submissionBudgetFallbacks",budgetFallbacks);}
    @Override public void close(){encoder.queueForDestroy(()->{keys.destroy();merge.destroy();gather.destroy();shadow.destroy();});}
}
