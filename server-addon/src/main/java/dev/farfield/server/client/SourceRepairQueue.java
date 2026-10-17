package dev.farfield.server.client;

import java.util.*;
import java.util.function.LongPredicate;

/** Client owner only. Missing raw dependencies rotate and retry at most once per five seconds. */
final class SourceRepairQueue {
    static final int CAPACITY=1024;
    private final LinkedHashMap<Long,Long> due=new LinkedHashMap<>();
    private long requested,repaired,overflow;
    private int discoveryCursor;
    /** Every bounded poll resumes at a different neighbor, including behind cached or unavailable prefixes. */
    void discover(List<Long> centers,int limit,LongPredicate allowed,LongPredicate cached){
        if(centers.isEmpty()){discoveryCursor=0;return;}
        if(limit<1)return;
        int total=Math.multiplyExact(centers.size(),9),start=Math.floorMod(discoveryCursor,total);
        int visits=Math.min(total,limit);
        for(int n=0;n<visits;n++){
            int index=(start+n)%total;long center=centers.get(index/9);
            int x=net.minecraft.world.level.ChunkPos.getX(center)+(index%3)-1;
            int z=net.minecraft.world.level.ChunkPos.getZ(center)+(index%9)/3-1;
            long key=net.minecraft.world.level.ChunkPos.pack(x,z);
            if(allowed.test(key)&&!cached.test(key))missing(key);
        }
        discoveryCursor=(start+visits)%total;
    }
    boolean missing(long key){
        if(due.containsKey(key))return true;
        if(due.size()==CAPACITY){overflow++;return false;}
        due.put(key,0L);return true;
    }
    boolean received(long key){if(due.remove(key)==null)return false;repaired++;return true;}
    List<Long> requests(long tick,int limit,LongPredicate allowed){
        var result=new ArrayList<Long>();
        for(var it=due.entrySet().iterator();it.hasNext()&&result.size()<limit;){var e=it.next();
            if(!allowed.test(e.getKey())){it.remove();continue;}
            if(tick>=e.getValue()){result.add(e.getKey());it.remove();}
        }
        for(long key:result)due.put(key,tick+100);requested+=result.size();return List.copyOf(result);
    }
    void removeIf(LongPredicate outside){due.keySet().removeIf(outside::test);}
    int size(){return due.size();}
    long requested(){return requested;}
    long repaired(){return repaired;}
    long overflow(){return overflow;}
}
