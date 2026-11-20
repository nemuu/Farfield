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
    static final int MAX_QUADS=262144, COMMAND_BYTES=20;
    private final VulkanDevice device;
    private final VulkanVisibility.ComputePipeline pipeline;
    private final VulkanVisibility.NativeBuffer indices;
    private final IdentityHashMap<Object,VulkanVisibility.NativeBuffer> commands=new IdentityHashMap<>();
    private long conversions;

    static boolean supported(int vertices,int firstVertex) {
        return firstVertex==0&&vertices>=0&&vertices%6==0&&vertices/6<=MAX_QUADS;
    }
    static int index(int triangleVertex) {
        int corner=switch(triangleVertex%6){case 0,3->0;case 1->1;case 2,4->2;default->3;};
        return triangleVertex/6*4+corner;
    }
    VulkanQuadIndexing(VulkanDevice device) {
        this.device=device;
        pipeline=new VulkanVisibility.ComputePipeline(device,"quad_indices.comp",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},16);
        VulkanVisibility.NativeBuffer created=null;
        java.nio.ByteBuffer data=null;
        try {
            data=MemoryUtil.memAlloc(MAX_QUADS*6*4).order(ByteOrder.nativeOrder());
            for(int i=0;i<MAX_QUADS*6;i++)data.putInt(index(i));data.flip();
            created=VulkanVisibility.NativeBuffer.create(device,data.remaining(),GpuBuffer.USAGE_INDEX|GpuBuffer.USAGE_COPY_DST,false);
            device.createCommandEncoder().writeToBuffer(created.slice(),data);
            indices=created;
        } catch(RuntimeException|Error failure) {
            if(created!=null)created.close();pipeline.destroy();throw failure;
        } finally {if(data!=null)MemoryUtil.memFree(data);}
    }
    VulkanVisibility.NativeBuffer storage(Object slot,int count) {
        long bytes=Math.max(64,Integer.highestOneBit(Math.max(1,count-1))<<1)*(long)COMMAND_BYTES;
        if(bytes>128L*1024*1024)throw new IllegalArgumentException("Indexed commands exceed storage range");
        var result=commands.get(slot);
        if(result==null||result.size()<bytes) {
            if(result!=null){commands.remove(slot);result.close();}
            var next=VulkanVisibility.NativeBuffer.create(device,bytes,GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);
            commands.put(slot,next);result=next;
        }
        return result;
    }
    void remove(Object slot) {
        var existing=commands.remove(slot);
        if(existing!=null)existing.close();
    }
    void convert(VkCommandBuffer command,VulkanVisibility.NativeBuffer source,
                 VulkanVisibility.NativeBuffer target,int count,VulkanVisibility.NativeBuffer counts,int batches,MemoryStack stack) {
        convert(command,source,target,count,counts,batches,(int)VulkanVisibility.drawCountOffset(0)/4,stack);
    }
    /** counterWord: index of batch 0's visible count in {@code counts} (the late stage keeps its own block). */
    void convert(VkCommandBuffer command,VulkanVisibility.NativeBuffer source,
                 VulkanVisibility.NativeBuffer target,int count,VulkanVisibility.NativeBuffer counts,int batches,int counterWord,MemoryStack stack) {
        VulkanVisibility.barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
        vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.pipeline);
        var writes=VkWriteDescriptorSet.calloc(3,stack);
        VulkanVisibility.bufferDescriptor(writes.get(0),0,source,0,source.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(1),1,target,0,target.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        VulkanVisibility.bufferDescriptor(writes.get(2),2,counts,0,counts.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.layout,0,writes);
        int capacity=batches>0&&batches<=65535&&count%batches==0&&!Boolean.getBoolean("farfield.fullCommandConversion")?count/batches:0;
        vkCmdPushConstants(command,pipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,stack.ints(count,capacity,counterWord,batches));
        if(capacity!=0)vkCmdDispatch(command,batches,4,1);
        else {int groups=(count+63)/64;vkCmdDispatch(command,Math.min(groups,65535),(groups+65534)/65535,1);}
        conversions++;
    }
    void bind(RenderPass pass) {pass.setIndexBuffer(indices,IndexType.INT);}
    long bytes() {return indices.size()+commands.values().stream().mapToLong(GpuBuffer::size).sum();}
    long conversions(){return conversions;}
    @Override public void close() {
        indices.close();commands.values().forEach(GpuBuffer::close);commands.clear();
        device.createCommandEncoder().queueForDestroy(pipeline::destroy);
    }
}
