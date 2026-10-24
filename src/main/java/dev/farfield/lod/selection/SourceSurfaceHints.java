package dev.farfield.lod.selection;
import dev.farfield.lod.hierarchy.LodNodeKey;import java.util.*;
/** Bounded scheduling hints from committed centers. Missing hints never assert missing or empty source. */
public final class SourceSurfaceHints {
 private final int capacity;private final LinkedHashMap<Long,BitSet> columns=new LinkedHashMap<>(16,.75f,true);
 public SourceSurfaceHints(int capacity){if(capacity<1)throw new IllegalArgumentException();this.capacity=capacity;}
 private static long column(LodNodeKey k){return (long)k.x()<<32|k.z()&0xffffffffL;}
 public boolean update(LodNodeKey k,boolean occupied){
  if(k.level()!=0||k.y()< -128||k.y()>=256)throw new IllegalArgumentException("Invalid native source layer");long column=column(k);var bits=columns.get(column);int before=bits==null?-1:bits.length();
  if(bits==null){if(!occupied)return false;bits=new BitSet();columns.put(column,bits);}bits.set(k.y()+128,occupied);int after=bits.length();if(bits.isEmpty())columns.remove(column);
  boolean changed=before!=after;while(columns.size()>capacity){columns.remove(columns.keySet().iterator().next());changed=true;}return changed;
 }
 public Map<Long,Integer> snapshot(){var out=new HashMap<Long,Integer>();columns.forEach((k,v)->out.put(k,v.length()-129));return Map.copyOf(out);}
 public static boolean preferred(Map<Long,Integer> hints,LodNodeKey key,int cameraY){var top=hints.get(column(key));return key.level()==0&&top!=null&&cameraY>=top-1&&key.y()>=top-1&&key.y()<=top;}
}
