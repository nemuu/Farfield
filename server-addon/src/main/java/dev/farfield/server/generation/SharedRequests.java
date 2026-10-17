package dev.farfield.server.generation;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Owner-thread subscribers share work, but never share cancellation of their individual futures. */
public final class SharedRequests<K,V> {
    public static final class Subscription<V> implements AutoCloseable {
        private final CompletableFuture<V> future;
        private final Runnable detach;
        private boolean closed;
        private Subscription(CompletableFuture<V> future,Runnable detach){this.future=future;this.detach=detach;}
        public CompletableFuture<V> future(){return future;}
        @Override public void close(){if(!closed){closed=true;detach.run();}}
        public static <V> Subscription<V> completed(V value){return new Subscription<>(CompletableFuture.completedFuture(value),()->{});}
        public static <V> Subscription<V> failed(Throwable error){return new Subscription<>(CompletableFuture.failedFuture(error),()->{});}
    }
    private final Map<K,Set<CompletableFuture<V>>> requests=new HashMap<>();
    private final Consumer<K> abandoned;
    public SharedRequests(Consumer<K> abandoned){this.abandoned=Objects.requireNonNull(abandoned);}
    public boolean containsKey(K key){return requests.containsKey(key);}
    public Subscription<V> subscribe(K key){
        var group=requests.computeIfAbsent(key,ignored->new LinkedHashSet<>());
        var future=new CompletableFuture<V>();group.add(future);
        return new Subscription<>(future,()->{
            if(requests.get(key)!=group||!group.remove(future))return;
            // Retire the group before callbacks; a callback may subscribe to this key again.
            boolean last=group.isEmpty();if(last)requests.remove(key);
            try{if(last)abandoned.accept(key);}finally{future.cancel(false);}
        });
    }
    public void finish(K key,V value,Throwable error){
        var group=requests.remove(key);if(group==null)return;
        for(var future:group)if(error==null)future.complete(value);else future.completeExceptionally(error);
    }
    public void cancelAll(){
        var groups=List.copyOf(requests.values());requests.clear();
        for(var group:groups)for(var future:group)future.cancel(false);
    }
    public int size(){return requests.size();}
}
