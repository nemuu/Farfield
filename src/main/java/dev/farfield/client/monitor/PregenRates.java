package dev.farfield.client.monitor;

import dev.farfield.monitor.Pregeneration;
import java.util.UUID;

/** Owned by a visible UI poller. Uses events, not changes in current residency or queue length. */
final class PregenRates {
    record Value(double received,double reused,double columns,double sections,boolean known) {
        static final Value UNKNOWN=new Value(0,0,0,0,false);
    }
    private UUID nonce;
    private Pregeneration.Reception previous;
    private long time;
    private Value value=Value.UNKNOWN;
    void sample(Pregeneration.Snapshot snapshot,long now){
        var s=snapshot.supply();var r=snapshot.reception();
        if(s==null||r==null||r.assembly()==null){clear();return;}
        long elapsed=now-time;var a=r.assembly();var old=previous==null?null:previous.assembly();
        if(s.nonce().equals(nonce)&&old!=null&&elapsed>0&&elapsed<=5_000_000_000L
                &&r.nativeReceived()>=previous.nativeReceived()&&r.cacheHits()>=previous.cacheHits()
                &&a.completedColumns()>=old.completedColumns()&&a.completedSections()>=old.completedSections()){
            double seconds=elapsed/1e9;
            value=new Value((r.nativeReceived()-previous.nativeReceived())/seconds,(r.cacheHits()-previous.cacheHits())/seconds,
                    (a.completedColumns()-old.completedColumns())/seconds,(a.completedSections()-old.completedSections())/seconds,true);
        }else value=Value.UNKNOWN;
        previous=r;nonce=s.nonce();time=now;
    }
    Value value(){return value;}
    void clear(){previous=null;nonce=null;time=0;value=Value.UNKNOWN;}
}
