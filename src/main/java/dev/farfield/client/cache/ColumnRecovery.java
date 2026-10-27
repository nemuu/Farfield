package dev.farfield.client.cache;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.function.Predicate;

/** Presence hints only. The serial commit owner rechecks before filling any missing section. */
public final class ColumnRecovery {
    private ColumnRecovery() {}
    public static int[] missing(int x,int z,int minY,int height,Predicate<LodNodeKey> present) {
        if(minY%16!=0||height<16||height%16!=0||height>4096)throw new IllegalArgumentException("Invalid column height");
        var result=new int[height/16];int size=0;
        for(int y=minY/16;y<(minY+height)/16;y++)if(!present.test(new LodNodeKey(0,x,y,z)))result[size++]=y;
        return java.util.Arrays.copyOf(result,size);
    }
    /** Bounded source discovery, including high-level gaps with missing intermediate geometry. */
    public static java.util.List<LodNodeKey> demanded(java.util.Collection<LodNodeKey> gaps,int minY,int height,
            Predicate<LodNodeKey> includes,Predicate<LodNodeKey> present){
        return new DemandCursor().demanded(gaps,minY,height,includes,present);
    }
    /** Each gap retains a small DFS frontier; one L2-or-smaller unit per fair turn. */
    public static final class DemandCursor {
        private int nextGroup;
        private final java.util.Map<LodNodeKey,java.util.ArrayDeque<LodNodeKey>> frontiers=new java.util.HashMap<>();
        public void clear(){nextGroup=0;frontiers.clear();}
        public java.util.List<LodNodeKey> demanded(java.util.Collection<LodNodeKey> gaps,int minY,int height,
                Predicate<LodNodeKey> includes,Predicate<LodNodeKey> present){
            return demanded(gaps,minY,height,includes,present,key->0);
        }
        public java.util.List<LodNodeKey> demanded(java.util.Collection<LodNodeKey> gaps,int minY,int height,
                Predicate<LodNodeKey> includes,Predicate<LodNodeKey> present,java.util.function.ToDoubleFunction<LodNodeKey> priority){
            return demanded(gaps,minY,height,includes,present,priority,key->{});
        }
        public java.util.List<LodNodeKey> demanded(java.util.Collection<LodNodeKey> gaps,int minY,int height,
                Predicate<LodNodeKey> includes,Predicate<LodNodeKey> present,java.util.function.ToDoubleFunction<LodNodeKey> priority,
                java.util.function.Consumer<LodNodeKey> availableSource){
            var ranks=new java.util.HashMap<LodNodeKey,Double>();
            java.util.Comparator<LodNodeKey> order=java.util.Comparator.comparingDouble((LodNodeKey key)->ranks.computeIfAbsent(key,priority::applyAsDouble))
                    .thenComparing(java.util.Comparator.comparingInt(LodNodeKey::level).reversed())
                    .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
            var groups=new java.util.ArrayList<>(new java.util.LinkedHashSet<>(gaps));groups.sort(order);
            var reordered=new java.util.HashSet<LodNodeKey>();
            if(groups.isEmpty()){clear();return java.util.List.of();}
            frontiers.keySet().retainAll(new java.util.HashSet<>(groups));
            var exhausted=new java.util.HashSet<LodNodeKey>();
            var result=new java.util.LinkedHashSet<LodNodeKey>();var columns=new java.util.HashSet<Long>();
            int visited=0,blocked=0,resume=-1;
            while(visited<8192&&result.size()<1024&&exhausted.size()<groups.size()){
                int index=Math.floorMod(nextGroup,groups.size());nextGroup=(index+1)%groups.size();
                var group=groups.get(index);if(exhausted.contains(group))continue;
                var pending=frontiers.computeIfAbsent(group,k->{var q=new java.util.ArrayDeque<LodNodeKey>();q.add(k);return q;});
                if(reordered.add(group)&&pending.size()>1){var ranked=new java.util.ArrayList<>(pending);ranked.sort(order);pending.clear();pending.addAll(ranked);}
                LodNodeKey unit=null;
                while(!pending.isEmpty()&&visited<8192){
                    var key=pending.removeFirst();
                    if(key.level()<=2){unit=key;break;}
                    visited++;
                    if(!includes.test(key)||dev.farfield.lod.hierarchy.HierarchyStorage.exterior(key,minY,height))continue;
                    var children=new java.util.ArrayList<>(key.children());children.sort(order);for(int i=7;i>=0;i--)pending.addFirst(children.get(i));
                }
                if(unit!=null){
                    int leaves=1<<(unit.level()*3),nodes=(leaves*8-1)/7;
                    if(visited+nodes>8192||result.size()+leaves>1024){pending.addFirst(unit);if(resume<0)resume=index;if(++blocked>=groups.size()-exhausted.size())break;continue;}
                    var walk=new java.util.ArrayDeque<LodNodeKey>();walk.add(unit);var missing=new java.util.ArrayList<LodNodeKey>();
                    while(!walk.isEmpty()){
                        var key=walk.removeFirst();visited++;
                        if(!includes.test(key)||dev.farfield.lod.hierarchy.HierarchyStorage.exterior(key,minY,height))continue;
                        if(key.level()==0){if(!present.test(key))missing.add(key);else availableSource.accept(key);continue;}
                        var children=new java.util.ArrayList<>(key.children());children.sort(order);for(int i=7;i>=0;i--)walk.addFirst(children.get(i));
                    }
                    var added=new java.util.HashSet<Long>();for(var key:missing){long column=((long)key.x()<<32)|(key.z()&0xffffffffL);if(!columns.contains(column))added.add(column);}
                    if(columns.size()+added.size()>112){pending.addFirst(unit);if(resume<0)resume=index;if(++blocked>=groups.size()-exhausted.size())break;continue;}
                    columns.addAll(added);result.addAll(missing);blocked=0;
                }
                if(pending.isEmpty()){frontiers.remove(group);exhausted.add(group);}
            }
            if(resume>=0)nextGroup=resume;
            return java.util.List.copyOf(result);
        }
    }
    public static boolean coversGroup(java.util.Set<LodNodeKey> gaps,LodNodeKey group){
        for(var key=group;;key=key.parent()){if(gaps.contains(key))return true;if(key.level()==dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL)return false;}
    }
    public static java.util.Set<LodNodeKey> rebuildGroups(java.util.Collection<LodNodeKey> gaps){
        var result=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>();
        for(var key:gaps){while(key.level()<2)key=key.parent();result.add(key);}
        return java.util.Collections.unmodifiableSet(result);
    }
}
