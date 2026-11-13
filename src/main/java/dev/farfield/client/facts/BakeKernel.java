package dev.farfield.client.facts;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * The GPU bake's cell kernel (farfield.bakeKernel; GPU-bake design 6.3) in Java: the exact contract the compute shader
 * implements, on flat arrays only.
 * <p>
 * For each core cell of a single-section numeric window it either skips the cell (air, or invisible without fluid), writes
 * the packed solid cell, or leaves it to the CPU path:
 * <ul>
 * <li>appearance: 0xff000000|map colour, tint in the high word;</li>
 * <li>metadata: global material ID (16 bits), light, layer and occlusion as {@code PackedVoxelCells} packs them;</li>
 * <li>face lights: the low 48 bits of {@link CellLight#combine}.</li>
 * </ul>
 * A cell goes to the CPU path when its state has no kernel entry: fluid, block-entity proxy, a position-dependent material,
 * or a value only a block hook can answer. The CPU then binds material IDs in cell order, so palettes are unchanged.
 */
final class BakeKernel {
    static final int SKIP=0,CELL=1,CPU=2;
    /** Entry word 0: bit 0 valid, bit 1 skip, bit 2 kernel; emission in bits 8..11; full collision in bit 12. */
    static final int VALID=1,SKIP_STATE=2,KERNEL=4,FULL=1<<12,WORDS=4;
    static final int MAX_MATERIALS=65536;

    /** One state's kernel inputs. Kernel entries carry the constant material; others only their flags. */
    record Entry(int flags,int mapColor,int tint,String key,int layer,int occlusion){
        static final Entry CPU_ONLY=new Entry(VALID,0,0,null,0,0),SKIPPED=new Entry(VALID|SKIP_STATE,0,0,null,0,0);
        static Entry kernel(int emission,boolean full,int mapColor,int tint,String key,int layer,int occlusion){
            return new Entry(VALID|KERNEL|(emission&15)<<8|(full?FULL:0),mapColor,tint,key,layer,occlusion);
        }
    }
    /** Immutable view of a table: entries by global state ID (WORDS each) and material keys by global material ID. */
    record Snapshot(int[] entries,String[] materialKeys){
        boolean has(int id){return id*WORDS<entries.length&&(entries[id*WORDS]&VALID)!=0;}
    }

    /** Per bake registry (one resource generation): grows as bakes meet new states. */
    static final class Table {
        private volatile Snapshot current=new Snapshot(new int[0],new String[0]);
        private final Map<String,Integer> materialIds=new HashMap<>();
        private final List<String> materialKeys=new ArrayList<>();
        Snapshot current(){return current;}
        /** Adds entries for {@code missing} (global state IDs), resolved by the caller's bake, and publishes a new snapshot. */
        synchronized Snapshot ensure(int[] missing,int count,IntFunction<Entry> resolve){
            var snapshot=current;int max=-1;
            for(int i=0;i<count;i++)if(!snapshot.has(missing[i]))max=Math.max(max,missing[i]);
            if(max<0)return snapshot;
            int[] entries=java.util.Arrays.copyOf(snapshot.entries,Math.max(snapshot.entries.length,(max+1)*WORDS));
            for(int i=0;i<count;i++){
                int id=missing[i];if((entries[id*WORDS]&VALID)!=0)continue;
                var entry=resolve.apply(id);int material=0;
                if((entry.flags()&KERNEL)!=0){
                    Integer known=materialIds.get(entry.key());
                    if(known==null&&materialKeys.size()<MAX_MATERIALS){known=materialKeys.size();materialKeys.add(entry.key());materialIds.put(entry.key(),known);}
                    if(known==null)entry=Entry.CPU_ONLY;else material=known;
                }
                entries[id*WORDS]=entry.flags();entries[id*WORDS+1]=entry.mapColor();entries[id*WORDS+2]=entry.tint();
                entries[id*WORDS+3]=material|(entry.layer()&3)<<16|(entry.occlusion()&63)<<18;
            }
            return current=new Snapshot(entries,materialKeys.toArray(String[]::new));
        }
    }

    /** Per-thread outputs of one kernel run. */
    static final class Output {
        final int[] kind=new int[4096],metadata=new int[4096];
        final long[] appearance=new long[4096],faces=new long[4096];
        private static final ThreadLocal<Output> LOCAL=ThreadLocal.withInitial(Output::new);
        static Output local(){return LOCAL.get();}
    }

    /** The kernel over the 16-cube core of a NumericBakeInput window (18 wide, one cell of border). */
    static void run(long[] window,int[] entries,Output out){
        for(int i=0;i<4096;i++){
            int at=NumericBakeInput.coreIndex(i&15,i>>>8,(i>>>4)&15);
            int id=NumericBakeInput.block(window[at]);
            if(id<0||id*WORDS>=entries.length){out.kind[i]=CPU;continue;}
            int flags=entries[id*WORDS];
            if((flags&VALID)==0||(flags&(SKIP_STATE|KERNEL))==0){out.kind[i]=CPU;continue;}
            if((flags&SKIP_STATE)!=0){out.kind[i]=SKIP;continue;}
            long sampled=CellLight.combine(light(window[at]),light(window[at-1]),light(window[at+1]),
                    light(window[at-NumericBakeInput.PLANE]),light(window[at+NumericBakeInput.PLANE]),
                    light(window[at-NumericBakeInput.WIDTH]),light(window[at+NumericBakeInput.WIDTH]),(flags>>>8)&15,(flags&FULL)!=0);
            int light=(int)(sampled>>>48),material=entries[id*WORDS+3];
            out.appearance[i]=Integer.toUnsignedLong(0xff000000|entries[id*WORDS+1])|((long)entries[id*WORDS+2]<<32);
            out.metadata[i]=(material&0xffff)|(light&255)<<16|((material>>>16)&3)<<24|((material>>>18)&63)<<26;
            out.faces[i]=sampled&0xffffffffffffL;
            out.kind[i]=CELL;
        }
    }
    private static int light(long cell){return NumericBakeInput.light(cell);}
}
