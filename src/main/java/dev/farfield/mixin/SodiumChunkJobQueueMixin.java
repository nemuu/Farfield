package dev.farfield.mixin;

import dev.farfield.client.SodiumBorrowBridge;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJob;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Lets idle Sodium ChunkBuilder worker threads cooperatively run short FarField tasks while keeping
 * Sodium's own {@code Semaphore} permit accounting and strict job priority completely intact.
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobQueue", remap = false)
abstract class SodiumChunkJobQueueMixin {
    @Shadow @Final private ConcurrentLinkedDeque<ChunkJob> jobs;
    @Shadow @Final private AtomicLong jobDurationSum;
    @Shadow @Final private Semaphore semaphore;
    @Shadow public abstract boolean isRunning();
    @Unique private SodiumBorrowBridge.WaiterQueue farfield$waiters;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void farfield$afterInit(CallbackInfo ci) {
        this.farfield$waiters = SodiumBorrowBridge.registerQueue(this);
    }

    @Inject(method = "waitForNextJob", at = @At("HEAD"), cancellable = true)
    private void farfield$waitOrBorrow(CallbackInfoReturnable<ChunkJob> cir) {
        if (!SodiumBorrowBridge.isBorrowEnabled()) return;
        var waiters = this.farfield$waiters;
        if (waiters == null) waiters = this.farfield$waiters = SodiumBorrowBridge.registerQueue(this);
        for (;;) {
            if (!this.isRunning()) {
                cir.setReturnValue(null);
                return;
            }
            if (this.semaphore.tryAcquire()) {
                ChunkJob job = this.jobs.poll();
                if (job != null) {
                    this.jobDurationSum.addAndGet(-job.getEstimatedDuration());
                }
                cir.setReturnValue(job);
                return;
            }
            if (SodiumBorrowBridge.tryRunBorrowedJob()) {
                continue;
            }
            var node = waiters.push(Thread.currentThread());
            try {
                if (!this.isRunning()) {
                    cir.setReturnValue(null);
                    return;
                }
                if (this.semaphore.tryAcquire()) {
                    ChunkJob job = this.jobs.poll();
                    if (job != null) {
                        this.jobDurationSum.addAndGet(-job.getEstimatedDuration());
                    }
                    cir.setReturnValue(job);
                    return;
                }
                if (SodiumBorrowBridge.hasBorrowableWork()) {
                    continue;
                }
                LockSupport.park(this);
                if (Thread.interrupted()) {
                    // WorkerRunnable treats a null return the same as catching InterruptedException.
                    cir.setReturnValue(null);
                    return;
                }
            } finally {
                waiters.remove(node);
            }
        }
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void farfield$afterAdd(ChunkJob job, boolean important, CallbackInfo ci) {
        if (SodiumBorrowBridge.isBorrowEnabled() && this.farfield$waiters != null) {
            this.farfield$waiters.wakeOne();
        }
    }

    @Inject(method = "stealJob", at = @At("RETURN"))
    private void farfield$afterSteal(ChunkJob job, CallbackInfoReturnable<Boolean> cir) {
        if (SodiumBorrowBridge.isBorrowEnabled() && this.farfield$waiters != null
                && !cir.getReturnValueZ() && this.semaphore.availablePermits() > 0) {
            this.farfield$waiters.wakeOne();
        }
    }

    @Inject(method = "shutdown", at = @At("RETURN"))
    private void farfield$afterShutdown(CallbackInfoReturnable<Collection<ChunkJob>> cir) {
        SodiumBorrowBridge.unregisterQueue(this);
    }
}
