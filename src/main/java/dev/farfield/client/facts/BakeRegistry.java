package dev.farfield.client.facts;

import dev.farfield.lod.facts.NumericFactRegistry;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.biome.Biome;

/** IDs live for one resource generation of one rebaker; immutable table snapshots serve workers. */
final class BakeRegistry {
    final long generation;
    private final Map<String,Integer> blocks=new ConcurrentHashMap<>(),biomes=new ConcurrentHashMap<>();
    private final IdentityHashMap<BlockState,Integer> stateIds=new IdentityHashMap<>();
    private final IdentityHashMap<Biome,Integer> biomeIds=new IdentityHashMap<>();
    private final List<BlockState> stateValues=new ArrayList<>();
    private final List<Biome> biomeValues=new ArrayList<>();
    private BlockState[] stateTable=new BlockState[0];
    private Biome[] biomeTable=new Biome[0];
    private final NumericFactRegistry facts=new NumericFactRegistry(key->blocks.getOrDefault(key,-1),key->biomes.getOrDefault(key,-1));
    private final TintPageCache tints=new TintPageCache();
    private final BakeKernel.Table kernel=new BakeKernel.Table();
    record View(NumericFactRegistry facts,BlockState[] states,Biome[] biomes,TintPageCache tints,BakeKernel.Table kernel){}
    BakeRegistry(long generation){this.generation=generation;}
    synchronized View view(Map<String,BlockState> states,Map<String,Biome> sourceBiomes){
        states.forEach((key,state)->blocks.putIfAbsent(key,state==null?-1:stateIds.computeIfAbsent(state,value->{int id=stateValues.size();stateValues.add(value);return id;})));
        sourceBiomes.forEach((key,biome)->biomes.putIfAbsent(key,biome==null?-1:biomeIds.computeIfAbsent(biome,value->{int id=biomeValues.size();biomeValues.add(value);return id;})));
        if(stateTable.length!=stateValues.size())stateTable=stateValues.toArray(BlockState[]::new);
        if(biomeTable.length!=biomeValues.size())biomeTable=biomeValues.toArray(Biome[]::new);
        return new View(facts,stateTable,biomeTable,tints,kernel);
    }
}
