package dev.farfield.lod.ids;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * Session-wide state and biome IDs of the direct path (in memory during a session and persisted like the database's
 * mappings). Thread-safe. State IDs fit 24 bits.
 * <p>
 * Each state also has class flags ({@link #AIR}, {@link #SOLID}, {@link #FLUID}) from a classifier, fixed when the ID is
 * assigned: the ID pyramid coarsens solid and fluid channels separately, like the baked tiles' two channels. Without a
 * classifier, the three vanilla air states are air and everything else is solid.
 */
public final class IdPalette {
    public static final int AIR=1,SOLID=2,FLUID=4;
    private final ConcurrentHashMap<String,Integer> states=new ConcurrentHashMap<>(),biomes=new ConcurrentHashMap<>();
    private final List<String> stateNames=new ArrayList<>(),biomeNames=new ArrayList<>();
    private volatile byte[] flags=new byte[0];
    private final ToIntFunction<String> classifier;
    public static final int MAX_STATES=(1<<24)-2;

    public IdPalette(){this(IdPalette::defaultClass);}
    public IdPalette(ToIntFunction<String> classifier){this.classifier=classifier;}
    public static int defaultClass(String key){
        return key.equals("minecraft:air")||key.equals("minecraft:cave_air")||key.equals("minecraft:void_air")?AIR:SOLID;
    }

    public int state(String key){
        Integer id=states.get(key);if(id!=null)return id;
        synchronized(this){
            id=states.get(key);if(id!=null)return id;
            if(stateNames.size()>=MAX_STATES)throw new IllegalStateException("Too many block states for the ID path");
            int value=classifier.applyAsInt(key);
            id=stateNames.size();stateNames.add(key);
            byte[] next=java.util.Arrays.copyOf(flags,id+1);next[id]=(byte)value;
            flags=next;states.put(key,id);return id;
        }
    }
    public int biome(String key){
        Integer id=biomes.get(key);if(id!=null)return id;
        synchronized(this){
            id=biomes.get(key);if(id!=null)return id;
            id=biomeNames.size();biomeNames.add(key);biomes.put(key,id);return id;
        }
    }
    /** Class flags of a state ID (0 for IDs outside the palette). */
    public int flags(int state){var f=flags;return state>=0&&state<f.length?f[state]:0;}
    /** Point-in-time read-only snapshot of per-state class flags for hot loops. */
    public byte[] flagsSnapshot(){return flags;}
    public boolean air(int state){return (flags(state)&AIR)!=0;}
    public synchronized String stateName(int id){return stateNames.get(id);}
    public synchronized String biomeName(int id){return biomeNames.get(id);}
    public synchronized int states(){return stateNames.size();}
    public synchronized int biomes(){return biomeNames.size();}
}
