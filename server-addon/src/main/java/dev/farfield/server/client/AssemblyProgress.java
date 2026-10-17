package dev.farfield.server.client;

import dev.farfield.monitor.Pregeneration;
import java.util.HashSet;
import java.util.Set;

/** Only the visible monitor builds this unique-column snapshot. No per-frame queue traversal. */
final class AssemblyProgress {
    private AssemblyProgress(){}
    static Pregeneration.Assembly snapshot(Set<Long> frontier,Set<Long> pending,Set<Long> refresh,Set<Long> edits,
                                           Set<Long> resumed,Set<Long> applied,Long active,boolean partial,
                                           long completedColumns,long completedSections){
        var keys=new HashSet<>(frontier);keys.addAll(pending);keys.addAll(refresh);keys.addAll(edits);if(active!=null)keys.add(active);
        int first=0,continuing=0,updating=0;
        for(long key:keys){
            if(applied.contains(key)||refresh.contains(key)||edits.contains(key))updating++;
            else if(resumed.contains(key)||partial&&active!=null&&active==key)continuing++;
            else first++;
        }
        return new Pregeneration.Assembly(first,continuing,updating,active==null?0:1,completedColumns,completedSections);
    }
}
