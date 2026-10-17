package dev.farfield.client.cache;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Short metadata locks only; no lock spans storage work or native capture. */
public final class RemoteAuthority {
    private final RemoteColumnEpochs columns=new RemoteColumnEpochs();
    public long columnEpoch(int x,int z){return columns.current(x,z);}
    private final Set<Ticket> active=new HashSet<>();
    private long conflicts,unrelated,lastConflictAgeNanos;
    public final class Ticket implements AutoCloseable {
        private final Set<LodNodeKey> sections;
        private final long started=System.nanoTime();
        private volatile boolean valid=true;
        private Ticket(Collection<LodNodeKey> sections){this.sections=Set.copyOf(sections);}
        public boolean valid(){return valid;}
        @Override public void close(){synchronized(RemoteAuthority.this){active.remove(this);}}
    }
    public synchronized Ticket track(Collection<LodNodeKey> sections){
        if(active.size()>=128)return null;
        var ticket=new Ticket(sections);active.add(ticket);return ticket;
    }
    public synchronized void columnChanged(int x,int z){columns.invalidate(x,z);invalidate(key->Math.floorDiv(x,1<<key.level())==key.x()&&Math.floorDiv(z,1<<key.level())==key.z());}
    public synchronized void sectionChanged(LodNodeKey section){columns.invalidate(section.x(),section.z());invalidate(key->Math.floorDiv(section.x(),1<<key.level())==key.x()
            &&Math.floorDiv(section.y(),1<<key.level())==key.y()&&Math.floorDiv(section.z(),1<<key.level())==key.z());}
    private void invalidate(java.util.function.Predicate<LodNodeKey> overlaps){
        boolean changed=false;
        for(var ticket:active)if(ticket.valid&&ticket.sections.stream().anyMatch(overlaps)){
            ticket.valid=false;changed=true;conflicts++;lastConflictAgeNanos=System.nanoTime()-ticket.started;
        }
        if(!changed&&!active.isEmpty())unrelated++;
    }
    public synchronized Map<String,Long> stats(){return Map.of("remoteAuthorityPending",(long)active.size(),
            "remoteAuthorityConflicts",conflicts,"remoteUnrelatedNativeChanges",unrelated,"remoteConflictAgeMicros",lastConflictAgeNanos/1000);}
}
