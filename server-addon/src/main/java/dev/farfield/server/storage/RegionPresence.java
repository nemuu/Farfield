package dev.farfield.server.storage;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.LongSupplier;

/** Worker-owned region-header hints. Presence never replaces FULL/light validation of a column. */
public final class RegionPresence {
    private record Entry(long epoch,long change,long expires,BitSet occupied){}
    private final LinkedHashMap<Path,Entry> entries=new LinkedHashMap<>(32,.75f,true);
    private final int limit;private final LongSupplier clock;private long reads,hits;
    public RegionPresence(int limit){this(limit,System::nanoTime);}
    public RegionPresence(int limit,LongSupplier clock){if(limit<1)throw new IllegalArgumentException();this.limit=limit;this.clock=clock;}
    public boolean any(Path path,int minX,int maxX,int minZ,int maxZ,long epoch,long change)throws IOException{
        if(minX<0||minZ<0||maxX>32||maxZ>32||minX>maxX||minZ>maxZ)throw new IllegalArgumentException();
        long now=clock.getAsLong();var entry=entries.get(path);
        if(entry==null||entry.epoch!=epoch||entry.change!=change||now>=entry.expires){
            var occupied=new BitSet(1024);reads++;
            if(Files.isRegularFile(path)){
                try(var file=new RandomAccessFile(path.toFile(),"r")){
                    if(file.length()>=8192){byte[] raw=new byte[4096];file.readFully(raw);var header=ByteBuffer.wrap(raw);
                        for(int i=0;i<1024;i++)if(header.getInt()!=0)occupied.set(i);}
                }catch(FileNotFoundException missing){if(Files.exists(path))throw missing;}
            }
            entry=new Entry(epoch,change,now+1_000_000_000L,occupied);entries.put(path,entry);
            while(entries.size()>limit)entries.pollFirstEntry();
        }else hits++;
        for(int z=minZ;z<maxZ;z++){int first=entry.occupied.nextSetBit(z*32+minX);if(first>=0&&first<z*32+maxX)return true;}
        return false;
    }
    /** Header-only admission hint. FULL/light/content validation still happens at read time. */
    public boolean all(Path path,int minX,int maxX,int minZ,int maxZ,long epoch,long change)throws IOException{
        if(!any(path,minX,maxX,minZ,maxZ,epoch,change))return false;
        var occupied=entries.get(path).occupied;
        for(int z=minZ;z<maxZ;z++)if(occupied.nextClearBit(z*32+minX)<z*32+maxX)return false;
        return true;
    }
    public long reads(){return reads;}
    public long hits(){return hits;}
    public int size(){return entries.size();}
}
