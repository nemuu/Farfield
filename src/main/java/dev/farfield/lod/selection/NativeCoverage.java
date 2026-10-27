package dev.farfield.lod.selection;
import dev.farfield.lod.hierarchy.LodNodeKey;import java.util.*;import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
/** Immutable native readiness published by the render owner; background workers never query Sodium. */
public final class NativeCoverage {
 private final int minY;private final Map<Long,int[]> columns;
 public NativeCoverage(int minY,Map<Long,int[]> columns){this.minY=minY;var copy=new Long2ObjectOpenHashMap<int[]>(columns.size());columns.forEach((k,v)->copy.put(k.longValue(),v.clone()));this.columns=Collections.unmodifiableMap(copy);}
 public static NativeCoverage empty(){return new NativeCoverage(0,Map.of());}
 public boolean ready(LodNodeKey key){if(key.level()!=0)return false;int bit=key.y()-minY;if(bit<0)return false;var words=columns.get((long)key.x()<<32|key.z()&0xffffffffL);return words!=null&&bit/32<words.length&&(words[bit/32]&(1<<bit%32))!=0;}
 /** Allocation-free range lookup in the same immutable masks used for native-loss recovery. */
 public boolean coversColumn(int x,int z,int sectionY,int sections){
  if(sections<1)return false;int bit=sectionY-minY;if(bit<0)return false;
  var words=columns.get((long)x<<32|z&0xffffffffL);if(words==null)return false;
  while(sections>0){int word=bit/32,offset=bit%32,count=Math.min(sections,32-offset);if(word>=words.length)return false;
   int mask=count==32?-1:((1<<count)-1)<<offset;if((words[word]&mask)!=mask)return false;bit+=count;sections-=count;}
  return true;
 }
 /** Sections leaving actual native coverage need LOD recovery even when the camera never moves. */
 public void forEachLost(NativeCoverage next,java.util.function.Consumer<LodNodeKey> lost){
  columns.forEach((column,words)->{
   int x=(int)(column>>32),z=(int)(long)column;
   var current=next.columns.get(column);
   for(int word=0;word<words.length;word++){
    int retained=minY==next.minY&&current!=null&&word<current.length?current[word]:0;
    for(int bits=words[word]&~retained;bits!=0;bits&=bits-1){
     var key=new LodNodeKey(0,x,minY+word*32+Integer.numberOfTrailingZeros(bits),z);
     if(minY==next.minY||!next.ready(key))lost.accept(key);
    }
   }
  });
 }
 /** Masks start at the queried origin section. Ignore ready bits beyond this coarse node's vertical span. */
 public static boolean anySection(int[] masks,int sections){
  if(sections<1)return false;
  for(int i=0;i<masks.length&&i*32<sections;i++){
   int remaining=sections-i*32,mask=remaining>=32?-1:(1<<remaining)-1;
   if((masks[i]&mask)!=0)return true;
  }
  return false;
 }
}
