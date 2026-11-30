package dev.farfield.client.render;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.backend.vulkan.*;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** Optional draw-command adapter; cached geometry and visibility retain their original ABI. */
final class VulkanQuadIndexing implements AutoCloseable {
    static final int MAX_QUADS=262144, MAX_SHORT_QUADS=16383, COMMAND_BYTES=20;
    private final VulkanDevice device;
    private final VulkanVisibility.ComputePipeline pipeline;
    private final VulkanVisibility.NativeBuffer indices;
    private final VulkanVisibility.NativeBuffer indices16;
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> commands=new IdentityHashMap<>();
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> discardCommands=new IdentityHashMap<>();
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> splitCounts=new IdentityHashMap<>();
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> cutoutCommands=new IdentityHashMap<>();
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> cutoutCounts=new IdentityHashMap<>();
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> softCommands=new IdentityHashMap<>();
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> softCounts=new IdentityHashMap<>();
    private long conversions;

    static boolean supported(int vertices,int firstVertex) {
        return firstVertex==0&&vertices>=0&&vertices%6==0&&vertices/6<=MAX_QUADS;
    }
    static boolean supportedShort(int vertices,int firstVertex) {
        return firstVertex==0&&vertices>=0&&vertices%6==0&&vertices/6<=MAX_SHORT_QUADS;
    }
    static int index(int triangleVertex) {
        int corner=switch(triangleVertex%6){case 0,3->0;case 1->1;case 2,4->2;default->3;};
        return triangleVertex/6*4+corner;
    }
    VulkanQuadIndexing(VulkanDevice device) {
        this.device=device;
        pipeline=new VulkanVisibility.ComputePipeline(device,"quad_indices.comp",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},24);
        VulkanVisibility.NativeBuffer created=null;
        VulkanVisibility.NativeBuffer created16=null;
        java.nio.ByteBuffer data=null;
        java.nio.ByteBuffer data16=null;
        try {
            data=MemoryUtil.memAlloc(MAX_QUADS*6*4).order(ByteOrder.nativeOrder());
            for(int i=0;i<MAX_QUADS*6;i++)data.putInt(index(i));data.flip();
            created=VulkanVisibility.NativeBuffer.create(device,data.remaining(),GpuBuffer.USAGE_INDEX|GpuBuffer.USAGE_COPY_DST,false);
            device.createCommandEncoder().writeToBuffer(created.slice(),data);
            indices=created;

            data16=MemoryUtil.memAlloc(MAX_SHORT_QUADS*6*2).order(ByteOrder.nativeOrder());
            for(int i=0;i<MAX_SHORT_QUADS*6;i++)data16.putShort((short)index(i));data16.flip();
            created16=VulkanVisibility.NativeBuffer.create(device,data16.remaining(),GpuBuffer.USAGE_INDEX|GpuBuffer.USAGE_COPY_DST,false);
            device.createCommandEncoder().writeToBuffer(created16.slice(),data16);
            indices16=created16;
        } catch(RuntimeException|Error failure) {
            if(created16!=null)created16.close();if(created!=null)created.close();pipeline.destroy();throw failure;
        } finally {if(data16!=null)MemoryUtil.memFree(data16);if(data!=null)MemoryUtil.memFree(data);}
    }
    private VulkanVisibility.NativeBuffer allocateStorage(
            IdentityHashMap<Object,VulkanVisibility.NativeBuffer> map,Object slot,long bytes,int usage) {
        if(bytes>128L*1024*1024)throw new IllegalArgumentException("Indexed commands exceed storage range");
        var result=map.get(slot);
        if(result==null||result.size()<bytes) {
            if(result!=null){map.remove(slot);result.close();}
            var next=VulkanVisibility.NativeBuffer.create(device,bytes,usage,false,VulkanBda.isEnabled(device));
            map.put(slot,next);result=next;
        }
        return result;
    }
    VulkanVisibility.NativeBuffer storage(Object slot,int count) {
        long bytes=Math.max(64,Integer.highestOneBit(Math.max(1,count-1))<<1)*(long)COMMAND_BYTES;
        return allocateStorage(commands,slot,bytes,GpuBuffer.USAGE_INDIRECT_PARAMETERS);
    }
    VulkanVisibility.NativeBuffer storageDiscard(Object slot,int count) {
        long bytes=Math.max(64,Integer.highestOneBit(Math.max(1,count-1))<<1)*(long)COMMAND_BYTES;
        return allocateStorage(discardCommands,slot,bytes,GpuBuffer.USAGE_INDIRECT_PARAMETERS);
    }
    VulkanVisibility.NativeBuffer splitCounts(Object slot,int batchCapacity) {
        long bytes=Math.max(64L,Math.max(1L,batchCapacity)*16L);
        return allocateStorage(splitCounts,slot,bytes,GpuBuffer.USAGE_INDIRECT_PARAMETERS);
    }
    VulkanVisibility.NativeBuffer storageCutout(Object slot,int count) {
        long bytes=Math.max(64,Integer.highestOneBit(Math.max(1,count-1))<<1)*(long)COMMAND_BYTES;
        return allocateStorage(cutoutCommands,slot,bytes,GpuBuffer.USAGE_INDIRECT_PARAMETERS);
    }
    VulkanVisibility.NativeBuffer cutoutCounts(Object slot,int batchCapacity) {
        long bytes=Math.max(64L,Math.max(1L,batchCapacity)*8L);
        return allocateStorage(cutoutCounts,slot,bytes,GpuBuffer.USAGE_INDIRECT_PARAMETERS);
    }
    VulkanVisibility.NativeBuffer storageSoft(Object slot,int count) {
        long bytes=Math.max(64,Integer.highestOneBit(Math.max(1,count-1))<<1)*8L;
        return allocateStorage(softCommands,slot,bytes,GpuBuffer.USAGE_COPY_DST);
    }
    VulkanVisibility.NativeBuffer softCounts(Object slot,int batchCapacity) {
        long bytes=Math.max(64L,Math.max(1L,batchCapacity)*8L);
        return allocateStorage(softCounts,slot,bytes,GpuBuffer.USAGE_COPY_DST);
    }
    long indexVkBuffer() { return indices.vkBuffer(); }
    long indexVkBuffer(boolean useShort) { return useShort ? indices16.vkBuffer() : indices.vkBuffer(); }
    void remove(Object slot) {
        var existing=commands.remove(slot);
        if(existing!=null)existing.close();
        var discard=discardCommands.remove(slot);
        if(discard!=null)discard.close();
        var counts=splitCounts.remove(slot);
        if(counts!=null)counts.close();
        var cutout=cutoutCommands.remove(slot);
        if(cutout!=null)cutout.close();
        var cCounts=cutoutCounts.remove(slot);
        if(cCounts!=null)cCounts.close();
        var soft=softCommands.remove(slot);
        if(soft!=null)soft.close();
        var sCounts=softCounts.remove(slot);
        if(sCounts!=null)sCounts.close();
    }
    void removeSoft(Object slot) {
        var soft=softCommands.remove(slot);
        if(soft!=null)soft.close();
        var sCounts=softCounts.remove(slot);
        if(sCounts!=null)sCounts.close();
    }
    /**
     * Converts visibility commands to indexed indirect commands, sorting front-to-back and splitting
     * discard-free solid draws from general discard-capable draws into separate indirect streams.
     */
    void convert(VkCommandBuffer command,VulkanVisibility.NativeBuffer source,VulkanVisibility.NativeBuffer commandKeys,
                 VulkanVisibility.NativeBuffer solidTarget,VulkanVisibility.NativeBuffer discardTarget,
                 VulkanVisibility.NativeBuffer splitCountsTarget,
                 int count,VulkanVisibility.NativeBuffer counts,int batches,int counterWord,int splitOffset,MemoryStack stack) {
        convert(command,source,commandKeys,solidTarget,discardTarget,splitCountsTarget,
                null,null,false,null,null,false,count,counts,batches,counterWord,splitOffset,stack);
    }
    void convert(VkCommandBuffer command,VulkanVisibility.NativeBuffer source,VulkanVisibility.NativeBuffer commandKeys,
                 VulkanVisibility.NativeBuffer solidTarget,VulkanVisibility.NativeBuffer discardTarget,
                 VulkanVisibility.NativeBuffer splitCountsTarget,
                 VulkanVisibility.NativeBuffer softTarget,VulkanVisibility.NativeBuffer softCountsTarget,boolean splitSoft,
                 int count,VulkanVisibility.NativeBuffer counts,int batches,int counterWord,int splitOffset,MemoryStack stack) {
        convert(command,source,commandKeys,solidTarget,discardTarget,splitCountsTarget,
                softTarget,softCountsTarget,splitSoft,null,null,false,
                count,counts,batches,counterWord,splitOffset,stack);
    }
    void convert(VkCommandBuffer command,VulkanVisibility.NativeBuffer source,VulkanVisibility.NativeBuffer commandKeys,
                 VulkanVisibility.NativeBuffer solidTarget,VulkanVisibility.NativeBuffer discardTarget,
                 VulkanVisibility.NativeBuffer splitCountsTarget,
                 VulkanVisibility.NativeBuffer softTarget,VulkanVisibility.NativeBuffer softCountsTarget,boolean splitSoft,
                 VulkanVisibility.NativeBuffer cutoutTarget,VulkanVisibility.NativeBuffer cutoutCountsTarget,boolean splitCutout,
                 int count,VulkanVisibility.NativeBuffer counts,int batches,int counterWord,int splitOffset,MemoryStack stack) {
        VulkanVisibility.barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
        vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.pipeline);
        boolean activeSoft=splitSoft&&softTarget!=null&&softCountsTarget!=null;
        boolean activeCutout=splitCutout&&cutoutTarget!=null&&cutoutCountsTarget!=null;
        var dummy=activeSoft?softTarget:solidTarget;
        var dummyCounts=activeSoft?softCountsTarget:splitCountsTarget;
        var outCutout=activeCutout?cutoutTarget:solidTarget;
        var outCutoutCounts=activeCutout?cutoutCountsTarget:splitCountsTarget;
        var writes=VkWriteDescriptorSet.calloc(10,stack);
        VulkanVisibility.bufferDescriptor(writes.get(0),0,source,0,source.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(1),1,solidTarget,0,solidTarget.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(2),2,counts,0,counts.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(3),3,commandKeys,0,commandKeys.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(4),4,discardTarget,0,discardTarget.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(5),5,splitCountsTarget,0,splitCountsTarget.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(6),6,dummy,0,dummy.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(7),7,dummyCounts,0,dummyCounts.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(8),8,outCutout,0,outCutout.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(9),9,outCutoutCounts,0,outCutoutCounts.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.layout,0,writes);
        int capacity=batches>0&&batches<=65535&&count%batches==0&&!Boolean.getBoolean("farfield.fullCommandConversion")?count/batches:0;
        int sortFlags=(Boolean.getBoolean("farfield.disableFrontToBack")?1:0)|(activeSoft?2:0)|(activeCutout?4:0);
        vkCmdPushConstants(command,pipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,
                stack.ints(count,capacity,counterWord,batches,sortFlags,splitOffset));
        if(capacity!=0)vkCmdDispatch(command,batches,1,1);
        else {int groups=(count+255)/256;vkCmdDispatch(command,Math.min(groups,65535),(groups+65534)/65535,1);}
        conversions++;
    }
    void bind(RenderPass pass) {bind(pass,false);}
    void bind(RenderPass pass,boolean useShort) {pass.setIndexBuffer(useShort?indices16:indices,useShort?IndexType.SHORT:IndexType.INT);}
    long bytes() {
        return indices.size()+indices16.size()
                +commands.values().stream().mapToLong(GpuBuffer::size).sum()
                +discardCommands.values().stream().mapToLong(GpuBuffer::size).sum()
                +splitCounts.values().stream().mapToLong(GpuBuffer::size).sum()
                +cutoutCommands.values().stream().mapToLong(GpuBuffer::size).sum()
                +cutoutCounts.values().stream().mapToLong(GpuBuffer::size).sum()
                +softCommands.values().stream().mapToLong(GpuBuffer::size).sum()
                +softCounts.values().stream().mapToLong(GpuBuffer::size).sum();
    }
    long conversions(){return conversions;}
    @Override public void close() {
        indices16.close();
        indices.close();
        commands.values().forEach(GpuBuffer::close);commands.clear();
        discardCommands.values().forEach(GpuBuffer::close);discardCommands.clear();
        splitCounts.values().forEach(GpuBuffer::close);splitCounts.clear();
        cutoutCommands.values().forEach(GpuBuffer::close);cutoutCommands.clear();
        cutoutCounts.values().forEach(GpuBuffer::close);cutoutCounts.clear();
        softCommands.values().forEach(GpuBuffer::close);softCommands.clear();
        softCounts.values().forEach(GpuBuffer::close);softCounts.clear();
        device.createCommandEncoder().queueForDestroy(pipeline::destroy);
    }
}
