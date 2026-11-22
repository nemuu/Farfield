package dev.farfield.client.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.SnapshotBudget;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.*;

/** Byte-bounded source ownership, separate from model/mesh admission. Methods serialize metadata only. */
public final class NativeCaptureBuffer {
    public enum Offer { ACCEPTED, UNCHANGED, FULL }
    public record Ticket(LodNodeKey key,long revision,long acceptedAt) {}
    public record Stats(long accepted,long reused,long persisted,int pending,int active,long bytes,long limit,long failures,long superseded) {}
    private static final long DIRECT_QUIET_NANOS=Math.clamp(Long.getLong("farfield.nativeDirectQuietMicros",10_000L),0L,100_000L)*1000L;
    private final SnapshotBudget budget;
    private final java.util.function.LongSupplier clock;
    private final boolean direct;
    private final Long2ObjectLinkedOpenHashMap<Entry> entries=new Long2ObjectLinkedOpenHashMap<>(256,0.75f);
    private final LongLinkedOpenHashSet dirty=new LongLinkedOpenHashSet(256,0.75f);
    private final LongLinkedOpenHashSet clean=new LongLinkedOpenHashSet(256,0.75f);
    private Object2ObjectLinkedOpenHashMap<LodNodeKey,Entry> unpackedEntries;
    private ObjectLinkedOpenHashSet<LodNodeKey> unpackedDirty,unpackedClean;
    private long version,accepted,reused,persisted,failures,superseded;
    private int active;
    private volatile int dirtyCount;
    private boolean retiring;
    private boolean hasClaimReadyHint;
    private long nextClaimReadyNanos;
    private final class Owned {
        final NativeSectionSnapshot core;int references=1;
        Owned(NativeSectionSnapshot core){this.core=core;}
        void release(){if(--references==0)budget.release(core.estimatedBytes());}
    }
    private static final class Entry {
        final LodNodeKey key;
        Owned owned;long revision,saved,retryAt,changedAt,firstDirty;boolean flight,valid=true;
        Entry(LodNodeKey key,Owned owned){this.key=key;this.owned=owned;}
    }
    public NativeCaptureBuffer(SnapshotBudget budget){this(budget,System::nanoTime,false);}
    NativeCaptureBuffer(SnapshotBudget budget,java.util.function.LongSupplier clock){this(budget,clock,false);}
    public static NativeCaptureBuffer direct(SnapshotBudget budget){return new NativeCaptureBuffer(budget,System::nanoTime,true);}
    NativeCaptureBuffer(SnapshotBudget budget,java.util.function.LongSupplier clock,boolean direct){this.budget=Objects.requireNonNull(budget);this.clock=clock;this.direct=direct;}
    private Entry getEntry(LodNodeKey key,long pk){
        return pk!=LodNodeKey.UNPACKED?entries.get(pk):(unpackedEntries==null?null:unpackedEntries.get(key));
    }
    private void putEntry(LodNodeKey key,long pk,Entry entry){
        if(pk!=LodNodeKey.UNPACKED)entries.put(pk,entry);
        else{if(unpackedEntries==null)unpackedEntries=new Object2ObjectLinkedOpenHashMap<>(8,0.75f);unpackedEntries.put(key,entry);}
    }
    private void removeEntry(LodNodeKey key,long pk){
        if(pk!=LodNodeKey.UNPACKED)entries.remove(pk);
        else if(unpackedEntries!=null)unpackedEntries.remove(key);
    }
    private boolean isDirty(LodNodeKey key,long pk){
        return pk!=LodNodeKey.UNPACKED?dirty.contains(pk):(unpackedDirty!=null&&unpackedDirty.contains(key));
    }
    private void syncDirtyCount(){dirtyCount=dirty.size()+(unpackedDirty==null?0:unpackedDirty.size());}
    private void addDirty(LodNodeKey key,long pk){
        if(pk!=LodNodeKey.UNPACKED)dirty.add(pk);
        else{if(unpackedDirty==null)unpackedDirty=new ObjectLinkedOpenHashSet<>(8,0.75f);unpackedDirty.add(key);}
        syncDirtyCount();
    }
    private void removeDirty(LodNodeKey key,long pk){
        if(pk!=LodNodeKey.UNPACKED)dirty.remove(pk);
        else if(unpackedDirty!=null)unpackedDirty.remove(key);
        syncDirtyCount();
    }
    private void addClean(LodNodeKey key,long pk){
        if(pk!=LodNodeKey.UNPACKED)clean.add(pk);
        else{if(unpackedClean==null)unpackedClean=new ObjectLinkedOpenHashSet<>(8,0.75f);unpackedClean.add(key);}
    }
    private void removeClean(LodNodeKey key,long pk){
        if(pk!=LodNodeKey.UNPACKED)clean.remove(pk);
        else if(unpackedClean!=null)unpackedClean.remove(key);
    }
    /** Batched direct offer: acquires the buffer lock and clock once per column instead of per section. */
    public synchronized boolean offerBatch(List<NativeSectionSnapshot> cores){
        if(retiring)throw new IllegalStateException("Retired native intake");
        if(cores.isEmpty())return true;
        long now=clock.getAsLong();
        for(int i=0,n=cores.size();i<n;i++){
            if(offerUnlocked(cores.get(i),now)==Offer.FULL)return false;
        }
        return true;
    }
    public synchronized Offer offer(NativeSectionSnapshot core){
        if(retiring)throw new IllegalStateException("Retired native intake");
        return offerUnlocked(core,clock.getAsLong());
    }
    private Offer offerUnlocked(NativeSectionSnapshot core,long now){
        var coreKey=core.key();long corePk=coreKey.packed();
        var old=getEntry(coreKey,corePk);
        if(old!=null&&old.valid&&old.owned.core.same(core)){reused++;return Offer.UNCHANGED;}
        long bytes=core.estimatedBytes();if(bytes>budget.limit())return Offer.FULL;
        if(!budget.tryAcquire(bytes)){
            // Never walk the full pending buffer on the client thread under backpressure.
            // Only persisted candidates are visited; rotate blocked neighbors for fair reclamation.
            int checked=0;
            if(!clean.isEmpty()){
                int limit=Math.min(128,clean.size());
                for(int i=0;i<limit&&!clean.isEmpty();i++){
                    checked++;
                    long pk=clean.removeFirstLong();var e=entries.get(pk);
                    if(e.flight||pk==corePk||neededByDirty(e.key)){clean.add(pk);continue;}
                    entries.remove(pk);e.owned.release();
                    if(budget.tryAcquire(bytes)){bytes=0;break;}
                }
            }
            if(bytes!=0&&unpackedClean!=null&&!unpackedClean.isEmpty()){
                int limit=Math.min(128-checked,unpackedClean.size());
                for(int i=0;i<limit&&!unpackedClean.isEmpty();i++){
                    var key=unpackedClean.removeFirst();var e=unpackedEntries.get(key);
                    if(e.flight||key.equals(coreKey)||neededByDirty(key)){unpackedClean.add(key);continue;}
                    unpackedEntries.remove(key);e.owned.release();
                    if(budget.tryAcquire(bytes)){bytes=0;break;}
                }
            }
            if(bytes!=0)return Offer.FULL;
        }
        removeClean(coreKey,corePk);
        var next=new Entry(coreKey,new Owned(core));putEntry(coreKey,corePk,next);
        if(old!=null){next.flight=old.flight;next.firstDirty=old.firstDirty;old.owned.release();}
        accepted++;
        if(direct){
            if(!isDirty(coreKey,corePk))next.firstDirty=now;
            next.changedAt=now;next.revision=++version;addDirty(coreKey,corePk);
            if(hasClaimReadyHint){
                long readyAt=Math.min(now+DIRECT_QUIET_NANOS,next.firstDirty+50_000_000L);
                if(readyAt<nextClaimReadyNanos)nextClaimReadyNanos=readyAt;
            }
            return Offer.ACCEPTED;
        }
        // Each target owns one latest demand. A neighbor update cannot overwrite an in-flight result unnoticed.
        for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
            int nx=coreKey.x()+x,ny=coreKey.y()+y,nz=coreKey.z()+z;
            long npk=LodNodeKey.pack(0,nx,ny,nz);
            Entry e;LodNodeKey key=null;
            if(npk!=LodNodeKey.UNPACKED){e=entries.get(npk);}
            else{key=new LodNodeKey(0,nx,ny,nz);e=unpackedEntries==null?null:unpackedEntries.get(key);}
            if(e!=null&&e.valid){
                if(npk!=LodNodeKey.UNPACKED){if(!dirty.contains(npk))e.firstDirty=now;e.changedAt=now;e.revision=++version;dirty.add(npk);clean.remove(npk);syncDirtyCount();}
                else{if(!isDirty(key,npk))e.firstDirty=now;e.changedAt=now;e.revision=++version;addDirty(key,npk);removeClean(key,npk);}
            }
        }
        hasClaimReadyHint=false;
        return Offer.ACCEPTED;
    }
    public synchronized Batch claim(int count){
        if(count<1||count>(direct?1024:8))throw new IllegalArgumentException("Invalid native batch");
        if(dirtyCount==0)return null;
        long now=clock.getAsLong();
        if(!retiring&&hasClaimReadyHint&&now<nextClaimReadyNanos)return null;
        var tickets=new ArrayList<Ticket>();var held=new LinkedHashMap<LodNodeKey,Owned>();long claimedBytes=0;
        long quiet=direct?DIRECT_QUIET_NANOS:50_000_000L,maxWait=direct?50_000_000L:500_000_000L;
        long earliestReady=Long.MAX_VALUE;
        for(var it=dirty.iterator();it.hasNext();){
            if(tickets.size()==count)break;
            long pk=it.nextLong();var e=entries.get(pk);
            if(e.flight)continue;
            long quietReady=retiring?Long.MIN_VALUE:Math.min(e.changedAt+quiet,e.firstDirty+maxWait);
            long readyAt=Math.max(e.retryAt,quietReady);
            if(now<readyAt){if(readyAt<earliestReady)earliestReady=readyAt;continue;}
            if(direct&&!tickets.isEmpty()&&claimedBytes+e.owned.core.estimatedBytes()>4L*1024*1024)break;
            e.flight=true;active++;var key=e.key;tickets.add(new Ticket(key,e.revision,e.changedAt));
            if(direct){e.owned.references++;held.put(key,e.owned);claimedBytes+=e.owned.core.estimatedBytes();continue;}
            for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
                int nx=key.x()+x,ny=key.y()+y,nz=key.z()+z;
                long npk=LodNodeKey.pack(0,nx,ny,nz);
                Entry source=npk!=LodNodeKey.UNPACKED?entries.get(npk):(unpackedEntries==null?null:unpackedEntries.get(new LodNodeKey(0,nx,ny,nz)));
                if(source!=null&&source.valid&&!held.containsKey(source.key)){source.owned.references++;held.put(source.key,source.owned);}
            }
        }
        if(unpackedDirty!=null&&!unpackedDirty.isEmpty()&&tickets.size()<count){
            for(var key:unpackedDirty){
                if(tickets.size()==count)break;var e=unpackedEntries.get(key);
                if(e.flight)continue;
                long quietReady=retiring?Long.MIN_VALUE:Math.min(e.changedAt+quiet,e.firstDirty+maxWait);
                long readyAt=Math.max(e.retryAt,quietReady);
                if(now<readyAt){if(readyAt<earliestReady)earliestReady=readyAt;continue;}
                if(direct&&!tickets.isEmpty()&&claimedBytes+e.owned.core.estimatedBytes()>4L*1024*1024)break;
                e.flight=true;active++;tickets.add(new Ticket(key,e.revision,e.changedAt));
                if(direct){e.owned.references++;held.put(key,e.owned);claimedBytes+=e.owned.core.estimatedBytes();continue;}
                for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
                    var neighbor=new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z);var source=getEntry(neighbor,neighbor.packed());
                    if(source!=null&&source.valid&&!held.containsKey(neighbor)){source.owned.references++;held.put(neighbor,source.owned);}
                }
            }
        }
        if(tickets.isEmpty()){
            hasClaimReadyHint=true;
            nextClaimReadyNanos=earliestReady;
            return null;
        }
        hasClaimReadyHint=false;
        return new Batch(tickets,held);
    }
    public synchronized boolean current(Ticket ticket){var k=ticket.key();var e=getEntry(k,k.packed());return e!=null&&e.valid&&e.revision==ticket.revision();}
    /** New remote/imported facts supersede retained vanilla observations outside the live native range. */
    public synchronized void invalidate(Collection<LodNodeKey> changed){
        hasClaimReadyHint=false;
        long now=clock.getAsLong();
        for(var key:changed){
            long pk=key.packed();var e=getEntry(key,pk);
            if(e!=null){e.valid=false;e.revision=++version;removeDirty(key,pk);removeClean(key,pk);if(!e.flight){removeEntry(key,pk);e.owned.release();}}
        }
        if(direct)return;
        for(var key:changed)for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
            int nx=key.x()+x,ny=key.y()+y,nz=key.z()+z;
            long npk=LodNodeKey.pack(0,nx,ny,nz);
            Entry e=npk!=LodNodeKey.UNPACKED?entries.get(npk):(unpackedEntries==null?null:unpackedEntries.get(new LodNodeKey(0,nx,ny,nz)));
            if(e!=null&&e.valid){
                if(!isDirty(e.key,npk))e.firstDirty=now;
                e.changedAt=now;e.revision=++version;addDirty(e.key,npk);removeClean(e.key,npk);
            }
        }
    }
    public boolean pending(LodNodeKey key){
        if(dirtyCount==0)return false;
        synchronized(this){return isDirty(key,key.packed());}
    }
    public boolean anyPendingInColumn(int x,int z,int minSy,int maxSyExclusive){
        if(dirtyCount==0)return false;
        synchronized(this){
            if(dirty.isEmpty()&&(unpackedDirty==null||unpackedDirty.isEmpty()))return false;
            for(int sy=minSy;sy<maxSyExclusive;sy++){
                long pk=LodNodeKey.pack(0,x,sy,z);
                if(pk!=LodNodeKey.UNPACKED){if(dirty.contains(pk))return true;}
                else if(unpackedDirty!=null&&unpackedDirty.contains(new LodNodeKey(0,x,sy,z)))return true;
            }
            return false;
        }
    }
    public boolean anyPendingInGroup(int ox,int oy,int oz){
        if(dirtyCount==0)return false;
        synchronized(this){
            for(int o=0;o<8;o++){
                int x=ox+(o&1),y=oy+((o>>>1)&1),z=oz+((o>>>2)&1);
                long pk=LodNodeKey.pack(0,x,y,z);
                if(pk!=LodNodeKey.UNPACKED){if(dirty.contains(pk))return true;}
                else if(unpackedDirty!=null&&unpackedDirty.contains(new LodNodeKey(0,x,y,z)))return true;
            }
            return false;
        }
    }
    public synchronized Stats stats(){
        int pendingCount=dirty.size()+(unpackedDirty==null?0:unpackedDirty.size());
        return new Stats(accepted,reused,persisted,pendingCount,active,budget.used(),budget.limit(),failures,superseded);
    }
    public synchronized void retire(){retiring=true;hasClaimReadyHint=false;trimClean();}
    /** I/O owner only after all claimed work settled. Keep neighbors needed by pending targets. */
    public synchronized List<NativeSectionSnapshot> checkpoint(){
        if(active!=0)throw new IllegalStateException("Native work still active");
        var out=new ArrayList<NativeSectionSnapshot>(entries.size()+(unpackedEntries==null?0:unpackedEntries.size()));
        for(var e:entries.values())out.add(e.owned.core);
        if(unpackedEntries!=null)for(var e:unpackedEntries.values())out.add(e.owned.core);
        return out;
    }
    public synchronized void checkpointed(){
        if(active!=0)throw new IllegalStateException("Native work still active");
        entries.values().forEach(e->e.owned.release());entries.clear();dirty.clear();clean.clear();
        if(unpackedEntries!=null){unpackedEntries.values().forEach(e->e.owned.release());unpackedEntries.clear();}
        if(unpackedDirty!=null)unpackedDirty.clear();
        if(unpackedClean!=null)unpackedClean.clear();
        dirtyCount=0;
        hasClaimReadyHint=false;
    }
    public synchronized void trimClean(){
        for(var it=clean.iterator();it.hasNext();){
            long pk=it.nextLong();var e=entries.get(pk);
            if(!e.flight&&!neededByDirty(e.key)){it.remove();entries.remove(pk);e.owned.release();}
        }
        if(unpackedClean!=null){
            var it=unpackedClean.iterator();
            while(it.hasNext()){var key=it.next();var e=unpackedEntries.get(key);if(!e.flight&&!neededByDirty(key)){it.remove();unpackedEntries.remove(key);e.owned.release();}}
        }
    }
    private boolean neededByDirty(LodNodeKey key){
        if(direct)return false;
        for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
            int nx=key.x()+x,ny=key.y()+y,nz=key.z()+z;
            long npk=LodNodeKey.pack(0,nx,ny,nz);
            if(npk!=LodNodeKey.UNPACKED){if(dirty.contains(npk))return true;}
            else if(unpackedDirty!=null&&unpackedDirty.contains(new LodNodeKey(0,nx,ny,nz)))return true;
        }
        return false;
    }
    public final class Batch implements AutoCloseable {
        private final List<Ticket> tickets;
        private final Map<LodNodeKey,Owned> held;
        private boolean finished;
        private Batch(List<Ticket> tickets,Map<LodNodeKey,Owned> held){this.tickets=List.copyOf(tickets);this.held=held;}
        public List<Ticket> tickets(){return tickets;}
        // Held input is already byte-charged until the last reader releases it. Reserve expanded page output/scratch separately.
        public long workingBytes(){
            if(direct){long bytes=256*1024;for(var source:held.values())bytes+=source.core.estimatedBytes()*3;return bytes;}
            long bytes=tickets.size()*3L*1024*1024+65536;
            // Source strings can remain referenced by new fact palettes after their core owner retires.
            for(var source:held.values())bytes+=source.core.estimatedBytes();return bytes;}
        /** Called on a CPU worker, using only immutable held inputs. */
        public List<dev.farfield.lod.facts.WorldSectionFacts> assemble(){
            var cores=new HashMap<LodNodeKey,NativeSectionSnapshot>();held.forEach((k,v)->cores.put(k,v.core));
            var pages=new FactsAssembler.PageBatch();var result=new ArrayList<dev.farfield.lod.facts.WorldSectionFacts>();
            for(var ticket:tickets){var facts=cores.get(ticket.key()).neighborhood(cores,pages).assemble();facts.contentHash();result.add(facts);}
            return result;
        }
        /** The steady-state native path performs no halo assembly or Minecraft access. */
        public List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> encodeCores()throws java.io.IOException {return encodeCores(false);}
        /** As {@link #encodeCores()}, skipping Zstd/raw payload encoding when {@code lite} is set (ID store holds content). */
        public List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> encodeCores(boolean lite)throws java.io.IOException {
            if(!direct)throw new IllegalStateException("Expected direct core intake");
            var result=new ArrayList<dev.farfield.lod.facts.CoreSourceCodec.Encoded>(tickets.size());
            boolean idOnly=lite&&dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()&&dev.farfield.lod.ids.IdSource.ENABLED;
            for(var ticket:tickets){
                var core=held.get(ticket.key()).core;
                result.add(idOnly?dev.farfield.lod.facts.CoreSourceCodec.encodeIdOnly(core)
                        :(lite?dev.farfield.lod.facts.CoreSourceCodec.encodeLite(core):dev.farfield.lod.facts.CoreSourceCodec.encode(core)));
            }
            return result;
        }
        /** Acknowledges only revisions that actually reached storage. A stale completion never loses new work. */
        public void finish(Set<LodNodeKey> saved,boolean failed){synchronized(NativeCaptureBuffer.this){
            if(finished)return;finished=true;hasClaimReadyHint=false;
            for(var ticket:tickets){
                var key=ticket.key();long pk=key.packed();
                var e=getEntry(key,pk);active--;e.flight=false;
                if(!e.valid){removeEntry(key,pk);e.owned.release();continue;}
                if(saved.contains(key)){e.saved=ticket.revision();persisted++;}
                if(e.saved==e.revision){removeDirty(key,pk);addClean(key,pk);}
                else if(!failed&&ticket.revision()!=e.revision)superseded++;
                if(failed){e.retryAt=clock.getAsLong()+1_000_000_000L;failures++;}
            }
            held.values().forEach(Owned::release);held.clear();if(retiring)trimClean();
        }}
        @Override public void close(){finish(Set.of(),false);}
    }
}
