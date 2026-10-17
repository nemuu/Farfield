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
    /** Nearby L0-L2 gaps only: 8192 visits, 1024 leaves and 112 columns per poll. */
    public static java.util.List<LodNodeKey> demanded(java.util.Collection<LodNodeKey> gaps,int minY,int height,
            Predicate<LodNodeKey> includes,Predicate<LodNodeKey> present){
        return new DemandCursor().demanded(gaps,minY,height,includes,present);
    }
    /** A stable unavailable prefix must not permanently hide later coverage groups. Owner-thread only. */
    public static final class DemandCursor {
        private int nextGroup;
        public void clear(){nextGroup=0;}
        public java.util.List<LodNodeKey> demanded(java.util.Collection<LodNodeKey> gaps,int minY,int height,
                Predicate<LodNodeKey> includes,Predicate<LodNodeKey> present){
            var groups=gaps.stream().filter(k->k.level()<=2).toList();
            if(groups.isEmpty()){clear();return java.util.List.of();}
            int first=Math.floorMod(nextGroup,groups.size()),visited=0;
            var result=new java.util.LinkedHashSet<LodNodeKey>();var pending=new java.util.ArrayDeque<LodNodeKey>();
            var columns=new java.util.HashSet<Long>();
            for(int n=0;n<groups.size();n++){
                int index=(first+n)%groups.size();var group=groups.get(index);
                int leaves=1<<(group.level()*3),nodes=(leaves*8-1)/7;
                // Reserve a complete group before expanding it; never lose the
                // unvisited tail of a partly expanded coverage dependency.
                if(result.size()+leaves>1024||visited+nodes>8192)break;
                var missing=new java.util.ArrayList<LodNodeKey>();pending.add(group);
                while(!pending.isEmpty()){
                    var key=pending.removeFirst();visited++;
                    if(!includes.test(key)||dev.farfield.lod.hierarchy.HierarchyStorage.exterior(key,minY,height))continue;
                    if(key.level()==0){if(!present.test(key))missing.add(key);continue;}
                    var children=key.children();for(int i=children.size()-1;i>=0;i--)pending.addFirst(children.get(i));
                }
                var addedColumns=new java.util.HashSet<Long>();
                for(var key:missing){long column=((long)key.x()<<32)|(key.z()&0xffffffffL);if(!columns.contains(column))addedColumns.add(column);}
                // The receiver can inspect all nine raw neighbors of these
                // columns within its existing 1024-visit allowance. This also
                // avoids two independent cursors repeatedly skipping the same
                // tail when the coverage groups rotate at a matching period.
                if(columns.size()+addedColumns.size()>112)break;
                columns.addAll(addedColumns);result.addAll(missing);nextGroup=(index+1)%groups.size();
            }
            return java.util.List.copyOf(result);
        }
    }
    public static java.util.Set<LodNodeKey> rebuildGroups(java.util.Collection<LodNodeKey> gaps){
        var result=new java.util.HashSet<LodNodeKey>();
        for(var key:gaps)if(key.level()<=2){while(key.level()<2)key=key.parent();result.add(key);}
        return java.util.Set.copyOf(result);
    }
}
