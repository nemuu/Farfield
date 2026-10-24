package dev.farfield.server.generation;
import java.io.*;import java.util.concurrent.*;
/** Pending saves yield the hierarchy worker; completion resumes source validation. */
public final class SourcePreparation {
 private CompletableFuture<?> pending;
 public synchronized boolean pending(){return pending!=null;}
 public synchronized void start(CompletableFuture<?> value){if(pending!=null)throw new IllegalStateException("Concurrent preflight save");pending=java.util.Objects.requireNonNull(value);}
 public synchronized void await()throws IOException{
  if(pending==null)return;if(!pending.isDone())throw new CoarseBuild.NotReadyException(pending);
  var done=pending;pending=null;
  try{done.join();}catch(CompletionException failed){var cause=failed.getCause();if(cause instanceof CoarseBuild.RetryException retry)throw retry;throw new IOException("Live coarse source save failed",cause);}catch(CancellationException cancelled){throw new InterruptedIOException("Coarse source preflight cancelled");}
 }
 public synchronized void cancel(){if(pending!=null){pending.cancel(false);pending=null;}}
}
