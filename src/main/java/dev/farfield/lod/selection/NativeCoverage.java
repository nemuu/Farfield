package dev.farfield.lod.selection;
import dev.farfield.lod.hierarchy.LodNodeKey;import java.util.*;
/** Immutable native readiness published by the render owner; background workers never query Sodium. */
public final class NativeCoverage {
 private final int minY;private final Map<Long,int[]> columns;
 public NativeCoverage(int minY,Map<Long,int[]> columns){this.minY=minY;var copy=new HashMap<Long,int[]>();columns.forEach((k,v)->copy.put(k,v.clone()));this.columns=Map.copyOf(copy);}
 public static NativeCoverage empty(){return new NativeCoverage(0,Map.of());}
 public boolean ready(LodNodeKey key){if(key.level()!=0)return false;int bit=key.y()-minY;if(bit<0)return false;var words=columns.get((long)key.x()<<32|key.z()&0xffffffffL);return words!=null&&bit/32<words.length&&(words[bit/32]&(1<<bit%32))!=0;}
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
