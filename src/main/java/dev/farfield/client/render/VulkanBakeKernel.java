package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.*;
import dev.farfield.FarField;
import dev.farfield.mixin.FrontendDeviceAccessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * The GPU bake kernel (bake_cells.comp; GPU-bake design 6.3) on the render thread's queue.
 * <ul>
 * <li>farfield.gpuBake: bakes hand their kernel input here as {@link Work}; each frame batches run on the GPU, and once a
 * batch's fence has passed its words are copied into the work's arrays and {@link Work#done} is called.</li>
 * <li>farfield.gpuBakeCheck=N: every Nth Java kernel run is also run here and compared word for word; nothing it writes
 * reaches a tile.</li>
 * </ul>
 * Nothing waits for the GPU: work that cannot run (no device, a failure, shutdown) is completed with {@code done(false)}
 * and its bake runs the Java kernel.
 */
public final class VulkanBakeKernel implements AutoCloseable {
    public static final int CHECK_EVERY=Integer.getInteger("farfield.gpuBakeCheck",0);
    public static final boolean GPU_BAKE=Boolean.getBoolean("farfield.gpuBake");
    /** Work queued or on the GPU; past this a bake keeps its kernel on the CPU. */
    public static final int IN_FLIGHT_LIMIT=Math.max(1,Integer.getInteger("farfield.gpuBakeInFlight",192));
    static final int BATCH=Math.clamp(Integer.getInteger("farfield.gpuBakeBatch",32),1,256),SLOTS=3,WINDOW=5832,CELLS=4096,WORDS=6;
    private static final int CHECK_QUEUE_LIMIT=64;

    /** One kernel run: inputs, the arrays the GPU words are copied into, and the completion. */
    public interface Work {
        long[] window();int[] entries();
        int[] kind();int[] metadata();long[] appearance();long[] faces();
        /** Render thread. True: the arrays hold the GPU's words. False: they were not written. */
        void done(boolean gpu);
    }
    /** A sampled Java kernel run, for the checker. */
    public record Job(long[] window,int[] entries,int[] kind,int[] metadata,long[] appearance,long[] faces){}

    private static final ConcurrentLinkedQueue<Work> WORK=new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Job> CHECKS=new ConcurrentLinkedQueue<>();
    private static final AtomicInteger WORK_IN_FLIGHT=new AtomicInteger(),CHECKS_QUEUED=new AtomicInteger(),SEQUENCE=new AtomicInteger();
    private static final LongAdder SUBMITTED=new LongAdder(),COMPLETED=new LongAdder(),FALLBACKS=new LongAdder(),
            OFFERED=new LongAdder(),DROPPED=new LongAdder(),CHECKED=new LongAdder(),MISMATCHED_JOBS=new LongAdder(),MISMATCHED_WORDS=new LongAdder(),
            DISPATCHES=new LongAdder(),RECORD_NANOS=new LongAdder(),READBACK_NANOS=new LongAdder(),FENCE_FRAMES=new LongAdder();
    private static volatile boolean active;
    private static volatile String failure="";

    /** Whether bakes may hand work here now. */
    public static boolean accepting(){return GPU_BAKE&&active&&failure.isEmpty()&&WORK_IN_FLIGHT.get()<IN_FLIGHT_LIMIT;}
    /** Any thread. Completes with done(false) at once when the GPU cannot take it. */
    public static void submit(Work work){
        WORK_IN_FLIGHT.incrementAndGet();SUBMITTED.increment();WORK.add(work);
        if(!active||!failure.isEmpty())drainFailed();
    }
    private static void drainFailed(){
        for(Work work;(work=WORK.poll())!=null;){WORK_IN_FLIGHT.decrementAndGet();FALLBACKS.increment();try{work.done(false);}catch(RuntimeException ignored){}}
        while(CHECKS.poll()!=null)CHECKS_QUEUED.decrementAndGet();
    }
    public static boolean sample(){return CHECK_EVERY>0&&SEQUENCE.incrementAndGet()%CHECK_EVERY==0&&CHECKS_QUEUED.get()<CHECK_QUEUE_LIMIT&&failure.isEmpty();}
    public static void offer(Job job){
        if(CHECKS_QUEUED.incrementAndGet()>CHECK_QUEUE_LIMIT){CHECKS_QUEUED.decrementAndGet();DROPPED.increment();return;}
        CHECKS.add(job);OFFERED.increment();
    }
    public static Map<String,Object> stats(){
        return Map.ofEntries(Map.entry("submitted",SUBMITTED.sum()),Map.entry("completed",COMPLETED.sum()),Map.entry("fallbacks",FALLBACKS.sum()),
                Map.entry("inFlight",(long)WORK_IN_FLIGHT.get()),Map.entry("dispatches",DISPATCHES.sum()),Map.entry("recordNanos",RECORD_NANOS.sum()),
                Map.entry("readbackNanos",READBACK_NANOS.sum()),Map.entry("fenceFrames",FENCE_FRAMES.sum()),
                Map.entry("checkOffered",OFFERED.sum()),Map.entry("checkDropped",DROPPED.sum()),Map.entry("checked",CHECKED.sum()),
                Map.entry("checkMismatchedJobs",MISMATCHED_JOBS.sum()),Map.entry("checkMismatchedWords",MISMATCHED_WORDS.sum()),Map.entry("failure",failure));
    }

    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;
    private final VulkanVisibility.ComputePipeline pipeline;
    private final Slot[] slots=new Slot[SLOTS];
    private static final class Slot {
        VulkanVisibility.NativeBuffer windows,cells,entries;int entryCapacity;
        List<Object> batch;GpuFence fence;int frames;
    }

    static VulkanBakeKernel create(){
        if(CHECK_EVERY<=0&&!GPU_BAKE)return null;
        if(!(RenderSystem.getDevice() instanceof FrontendDeviceAccessor access)||!(access.farfield$backend() instanceof VulkanDevice device)){
            failure="no Vulkan device";drainFailed();return null;
        }
        try{var kernel=new VulkanBakeKernel(device);active=true;return kernel;}
        catch(RuntimeException|Error error){failure=error.toString();FarField.LOGGER.warn("FarField GPU bake kernel unavailable",error);drainFailed();return null;}
    }
    private VulkanBakeKernel(VulkanDevice device){
        this.device=device;encoder=device.createCommandEncoder();
        pipeline=new VulkanVisibility.ComputePipeline(device,"bake_cells.comp",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},8);
        try{
            for(int i=0;i<SLOTS;i++){
                var slot=new Slot();
                slots[i]=slot;
                slot.windows=VulkanVisibility.NativeBuffer.create(device,(long)BATCH*WINDOW*8,GpuBuffer.USAGE_MAP_WRITE,true);
                slot.cells=VulkanVisibility.NativeBuffer.create(device,(long)BATCH*CELLS*WORDS*4,GpuBuffer.USAGE_MAP_READ,true);
            }
        }catch(RuntimeException|Error failure){
            for(var slot:slots)if(slot!=null){
                if(slot.windows!=null)slot.windows.close();
                if(slot.cells!=null)slot.cells.close();
                if(slot.entries!=null)slot.entries.close();
            }
            pipeline.destroy();
            throw failure;
        }
    }

    /** Once per frame on the render thread: finish completed batches, then fill free slots. */
    void frame(){
        try{
            for(var slot:slots)if(slot.fence!=null){
                slot.frames++;
                if(!slot.fence.awaitCompletion(0))continue;
                slot.fence.close();slot.fence=null;FENCE_FRAMES.add(slot.frames);finish(slot);
            }
            for(var slot:slots){
                if(slot.fence!=null)continue;
                var batch=nextBatch();if(batch.isEmpty())break;
                submit(slot,batch);
            }
        }catch(RuntimeException|Error error){
            failure=error.toString();FarField.LOGGER.warn("FarField GPU bake kernel failed; bakes use the CPU kernel",error);
            for(var slot:slots)abandon(slot);
            drainFailed();
        }
    }
    /** Up to BATCH items sharing one table: work first, then checks. */
    private List<Object> nextBatch(){
        var batch=new ArrayList<Object>(BATCH);int[] table=null;
        var deferred=new ArrayList<Work>();
        for(Work work;batch.size()<BATCH&&(work=WORK.poll())!=null;){
            if(table==null)table=work.entries();
            if(work.entries()==table||java.util.Arrays.equals(work.entries(),table))batch.add(work);else deferred.add(work);
        }
        WORK.addAll(deferred);
        var later=new ArrayList<Job>();
        for(Job job;batch.size()<BATCH&&(job=CHECKS.poll())!=null;){
            if(table==null)table=job.entries();
            if(job.entries()==table||java.util.Arrays.equals(job.entries(),table)){CHECKS_QUEUED.decrementAndGet();batch.add(job);}else later.add(job);
        }
        CHECKS.addAll(later);
        return batch;
    }
    private static long[] window(Object item){return item instanceof Work work?work.window():((Job)item).window();}
    private static int[] entries(Object item){return item instanceof Work work?work.entries():((Job)item).entries();}
    private void submit(Slot slot,List<Object> batch){
        long started=System.nanoTime();int[] table=entries(batch.getFirst());
        if(slot.entries==null||slot.entryCapacity<table.length){
            if(slot.entries!=null){slot.entries.close();slot.entries=null;slot.entryCapacity=0;}
            int nextCap=Math.max(1024,Integer.highestOneBit(Math.max(1,table.length))*2);
            slot.entries=VulkanVisibility.NativeBuffer.create(device,nextCap*4L,GpuBuffer.USAGE_MAP_WRITE,true);
            slot.entryCapacity=nextCap;
        }
        try(var mapped=slot.entries.map(0,Math.max(4,table.length*4L),false,true)){
            mapped.data().order(ByteOrder.nativeOrder()).asIntBuffer().put(table);
        }
        try(var mapped=slot.windows.map(0,(long)batch.size()*WINDOW*8,false,true)){
            var data=mapped.data().order(ByteOrder.nativeOrder()).asLongBuffer();
            for(var item:batch)data.put(window(item),0,WINDOW);
        }
        VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        var command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
        try(MemoryStack stack=MemoryStack.stackPush()){
            vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.pipeline);
            var writes=VkWriteDescriptorSet.calloc(3,stack);
            VulkanVisibility.bufferDescriptor(writes.get(0),0,slot.windows,0,slot.windows.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            VulkanVisibility.bufferDescriptor(writes.get(1),1,slot.entries,0,slot.entries.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            VulkanVisibility.bufferDescriptor(writes.get(2),2,slot.cells,0,slot.cells.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.layout,0,writes);
            ByteBuffer push=stack.malloc(8).order(ByteOrder.nativeOrder());push.putInt(batch.size()).putInt(table.length).flip();
            vkCmdPushConstants(command,pipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
            vkCmdDispatch(command,batch.size()*CELLS/256,1,1);
            VulkanVisibility.barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,VK_PIPELINE_STAGE_HOST_BIT,VK_ACCESS_HOST_READ_BIT,stack);
        }
        if(shared==null){
            VulkanVisibility.check(vkEndCommandBuffer(command),"finish bake kernel");encoder.execute(command);
        }
        slot.fence=RenderSystem.getDevice().createCommandEncoder().createFence();slot.batch=batch;slot.frames=0;
        DISPATCHES.increment();RECORD_NANOS.add(System.nanoTime()-started);
    }
    private void finish(Slot slot){
        var batch=slot.batch;slot.batch=null;if(batch==null)return;
        long started=System.nanoTime();
        RuntimeException callbackFailure=null;
        try(var mapped=slot.cells.map(0,(long)batch.size()*CELLS*WORDS*4,true,false)){
            var words=mapped.data().order(ByteOrder.nativeOrder()).asIntBuffer();
            int[] row=new int[CELLS*WORDS];
            for(int j=0;j<batch.size();j++){
                words.get(j*CELLS*WORDS,row);
                if(batch.get(j) instanceof Work work){
                    try{
                        int[] kind=work.kind(),metadata=work.metadata();long[] appearance=work.appearance(),faces=work.faces();
                        for(int i=0;i<CELLS;i++){
                            int at=i*WORDS;kind[i]=row[at];
                            if(row[at]!=1)continue;
                            metadata[i]=row[at+1];appearance[i]=row[at+2]&0xffffffffL|(long)row[at+3]<<32;faces[i]=row[at+4]&0xffffffffL|(long)row[at+5]<<32;
                        }
                        COMPLETED.increment();
                        work.done(true);
                    }catch(RuntimeException err){
                        if(callbackFailure==null)callbackFailure=err;else callbackFailure.addSuppressed(err);
                    }finally{
                        WORK_IN_FLIGHT.decrementAndGet();
                    }
                }else compare((Job)batch.get(j),row);
            }
        }
        READBACK_NANOS.add(System.nanoTime()-started);
        if(callbackFailure!=null)throw callbackFailure;
    }
    private static void compare(Job job,int[] row){
        long wrong=0;
        for(int i=0;i<CELLS;i++){
            int at=i*WORDS,kind=row[at];
            if(kind!=job.kind()[i]){wrong++;continue;}
            if(kind!=1)continue;
            if(row[at+1]!=job.metadata()[i])wrong++;
            if((row[at+2]&0xffffffffL|(long)row[at+3]<<32)!=job.appearance()[i])wrong++;
            if((row[at+4]&0xffffffffL|(long)row[at+5]<<32)!=job.faces()[i])wrong++;
        }
        CHECKED.increment();
        if(wrong>0){
            MISMATCHED_WORDS.add(wrong);
            if(MISMATCHED_JOBS.sum()<3)FarField.LOGGER.warn("FarField GPU bake kernel differs from the Java kernel in {} words",wrong);
            MISMATCHED_JOBS.increment();
        }
    }
    /** Ends a slot's batch without its results: work falls back to the CPU kernel. */
    private void abandon(Slot slot){
        if(slot.fence!=null){slot.fence.close();slot.fence=null;}
        var batch=slot.batch;slot.batch=null;
        if(batch!=null)for(var item:batch)if(item instanceof Work work){WORK_IN_FLIGHT.decrementAndGet();FALLBACKS.increment();work.done(false);}
    }
    @Override public void close(){
        active=false;
        for(var slot:slots){
            abandon(slot);
            if(slot.windows!=null){slot.windows.close();slot.windows=null;}
            if(slot.cells!=null){slot.cells.close();slot.cells=null;}
            if(slot.entries!=null){slot.entries.close();slot.entries=null;slot.entryCapacity=0;}
        }
        drainFailed();encoder.queueForDestroy(pipeline::destroy);
    }
}
