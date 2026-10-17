package dev.farfield.server.client;

import java.util.*;

/** Surface/edited sections first, with no omission of air, halo neighbors or lower sections. */
final class SectionOrder {
    private SectionOrder() {}
    static int[] recovery(int[] order,int[] missing){
        var selected=new HashSet<Integer>();for(int y:missing)selected.add(y);
        int[] result=Arrays.stream(order).filter(selected::contains).toArray();
        if(result.length==0||result.length!=missing.length)throw new IllegalArgumentException("Invalid missing section hint");
        return result;
    }
    static int[] prioritizeRemaining(int[] order,int cursor,Set<Integer> priority){
        if(cursor<0||cursor>order.length)throw new IllegalArgumentException("Invalid section cursor");
        int[] result=order.clone();int into=cursor;
        for(int i=cursor;i<order.length;i++)if(priority.contains(order[i]))result[into++]=order[i];
        for(int i=cursor;i<order.length;i++)if(!priority.contains(order[i]))result[into++]=order[i];
        return result;
    }
    static int[] create(int minY,int height,int surface,Set<Integer> changed){
        if(minY%16!=0||height<16||height%16!=0)throw new IllegalArgumentException("Unaligned height");
        var sections=new ArrayList<Integer>();
        for(int y=minY/16;y<(minY+height)/16;y++)sections.add(y);
        sections.sort(Comparator.<Integer>comparingInt(y->changed.isEmpty()?0:changed.stream().mapToInt(c->Math.abs(y-c)).min().orElse(0))
                .thenComparingInt(y->Math.abs(y-surface)).thenComparing(Comparator.reverseOrder()));
        return sections.stream().mapToInt(Integer::intValue).toArray();
    }
}
