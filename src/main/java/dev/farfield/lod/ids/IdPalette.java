package dev.farfield.lod.ids;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * Session-wide state and biome IDs of the direct path (in memory during a session and persisted like the database's
 * mappings). Thread-safe with lock-free reads. State IDs fit 24 bits.
 * <p>
 * Each state also has class flags ({@link #AIR}, {@link #SOLID}, {@link #FLUID}) from a classifier, fixed when the ID is
 * assigned: the ID pyramid coarsens solid and fluid channels separately, like the baked tiles' two channels. Without a
 * classifier, the three vanilla air states are air and everything else is solid.
 */
public final class IdPalette {
    public static final int AIR=1,SOLID=2,FLUID=4;
    private final ConcurrentHashMap<String,Integer> states=new ConcurrentHashMap<>(),biomes=new ConcurrentHashMap<>();
    private volatile String[] stateNames=new String[64],biomeNames=new String[64];
    private volatile int stateCount,biomeCount;
    private volatile byte[] flags=new byte[0];
    private final ToIntFunction<String> classifier;
    public static final int MAX_STATES=(1<<24)-2;

    public IdPalette(){this(IdPalette::defaultClass);}
    public IdPalette(ToIntFunction<String> classifier){this.classifier=classifier;}
    public static int defaultClass(String key){
        return key.equals("minecraft:air")||key.equals("minecraft:cave_air")||key.equals("minecraft:void_air")?AIR:SOLID;
    }

    public synchronized boolean bindOrdered(List<String> incomingStates, List<String> incomingBiomes) {
        if (incomingStates.size() > MAX_STATES) return false;
        int existingStates = stateCount;
        String[] curStates = stateNames;
        for (int i = 0; i < Math.min(incomingStates.size(), existingStates); i++) {
            if (!curStates[i].equals(incomingStates.get(i))) return false;
        }
        int existingBiomes = biomeCount;
        String[] curBiomes = biomeNames;
        for (int i = 0; i < Math.min(incomingBiomes.size(), existingBiomes); i++) {
            if (!curBiomes[i].equals(incomingBiomes.get(i))) return false;
        }
        if (incomingStates.size() > existingStates) {
            var seenNew = new java.util.HashSet<String>(Math.min(incomingStates.size() - existingStates, 65_536));
            for (int i = existingStates; i < incomingStates.size(); i++) {
                String name = incomingStates.get(i);
                if (states.containsKey(name) || !seenNew.add(name)) return false;
            }
        }
        if (incomingBiomes.size() > existingBiomes) {
            var seenNew = new java.util.HashSet<String>(Math.min(incomingBiomes.size() - existingBiomes, 65_536));
            for (int i = existingBiomes; i < incomingBiomes.size(); i++) {
                String name = incomingBiomes.get(i);
                if (biomes.containsKey(name) || !seenNew.add(name)) return false;
            }
        }
        for (int i = existingStates; i < incomingStates.size(); i++) {
            String key = incomingStates.get(i);
            appendStateLocked(key, classifier.applyAsInt(key));
        }
        for (int i = existingBiomes; i < incomingBiomes.size(); i++) {
            appendBiomeLocked(incomingBiomes.get(i));
        }
        return true;
    }

    public int state(String key){
        Integer id=states.get(key);if(id!=null)return id;
        int value=classifier.applyAsInt(key);
        synchronized(this){
            id=states.get(key);if(id!=null)return id;
            return appendStateLocked(key,value);
        }
    }
    public int biome(String key){
        Integer id=biomes.get(key);if(id!=null)return id;
        synchronized(this){
            id=biomes.get(key);if(id!=null)return id;
            return appendBiomeLocked(key);
        }
    }
    private int appendStateLocked(String key,int value){
        int id=stateCount;
        if(id>=MAX_STATES)throw new IllegalStateException("Too many block states for the ID path");
        String[] names=stateNames;
        if(id>=names.length)names=Arrays.copyOf(names,names.length*2);
        names[id]=key;
        stateNames=names;
        byte[] nextFlags=Arrays.copyOf(flags,id+1);
        nextFlags[id]=(byte)value;
        flags=nextFlags;
        stateCount=id+1;
        states.put(key,id);
        return id;
    }
    private int appendBiomeLocked(String key){
        int id=biomeCount;
        String[] names=biomeNames;
        if(id>=names.length)names=Arrays.copyOf(names,names.length*2);
        names[id]=key;
        biomeNames=names;
        biomeCount=id+1;
        biomes.put(key,id);
        return id;
    }
    /** Class flags of a state ID (0 for IDs outside the palette). */
    public int flags(int state){var f=flags;return state>=0&&state<f.length?f[state]:0;}
    /** Point-in-time read-only snapshot of per-state class flags for hot loops. */
    public byte[] flagsSnapshot(){return flags;}
    public boolean air(int state){return (flags(state)&AIR)!=0;}
    public String stateName(int id){
        int count=stateCount;
        if(id<0||id>=count)throw new IndexOutOfBoundsException(id);
        return stateNames[id];
    }
    public String biomeName(int id){
        int count=biomeCount;
        if(id<0||id>=count)throw new IndexOutOfBoundsException(id);
        return biomeNames[id];
    }
    public int states(){return stateCount;}
    public int biomes(){return biomeCount;}
}
