package dev.farfield.lod.selection;

import java.util.Set;
import java.util.function.Predicate;

/** Owner-thread readiness counter. Ordinary residency changes never scan the desired set. */
public final class DesiredResidency<K> {
    private Set<K> desired=Set.of();
    private int missing;
    /** The caller publishes an immutable desired set and current membership. */
    public void desire(Set<K> next,Predicate<K> resident) {
        if(next==desired)return;
        if(next instanceof IncrementalSet<K> snapshot){
            int[] count={missing};snapshot.changesFrom(desired,(key,present)->{if(!resident.test(key))count[0]+=present?1:-1;});
            if(count[0]<0||count[0]>next.size())throw new IllegalStateException("Unbalanced desired delta");
            desired=next;missing=count[0];return;
        }
        int absent=0;for(K key:next)if(!resident.test(key))absent++;
        desired=next;missing=absent;
    }
    public void changed(K key,boolean before,boolean after) {
        if(before==after||desired.isEmpty()||!desired.contains(key))return;
        missing+=after?-1:1;
        if(missing<0||missing>desired.size())throw new IllegalStateException("Unbalanced residency update");
    }
    public boolean complete(){return missing==0;}
    public int missing(){return missing;}
    public void clear(){desired=Set.of();missing=0;}
}
