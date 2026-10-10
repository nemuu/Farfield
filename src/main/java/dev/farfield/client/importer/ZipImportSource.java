package dev.farfield.client.importer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Read-only ZIP plus a bounded, private, region-only temporary cache. Never extracts an entry path. */
final class ZipImportSource implements ImportSource.Opened {
    static final long MAX_REGION_BYTES=256L*1024*1024;
    static final long MAX_TEMP_BYTES=512L*1024*1024;
    static final int MAX_ENTRIES=131_072,MAX_CACHED_REGIONS=4;
    private static final long MAX_DIRECTORY_BYTES=32L*1024*1024;
    private static final long MAX_PREFIX_CHARACTERS=8L*1024*1024;
    private static final int MAX_PATH_DEPTH=32,MAX_PATH_PREFIXES=262_144;
    private final ZipFile zip;
    private final BooleanSupplier cancelled;
    private final Map<String,ZipEntry> entries=new HashMap<>();
    private final LinkedHashMap<String,CachedRegion> cache=new LinkedHashMap<>(8,.75f,true);
    private final List<String> regions;
    private final String prefix;
    private Path temporaryDirectory;
    private long cachedBytes;
    private boolean closed;
    private static final class CachedRegion {
        final Path path;final long bytes;int readers;
        CachedRegion(Path path,long bytes){this.path=path;this.bytes=bytes;}
    }

    ZipImportSource(Path archive,String dimensionRegionPath,BooleanSupplier cancelled)throws IOException{
        this.cancelled=cancelled;
        checkCentralDirectory(archive);
        this.zip=new ZipFile(archive.toFile(),ZipFile.OPEN_READ);
        try{
            var paths=new HashMap<String,String>();var files=new HashSet<String>();var roots=new ArrayList<String>();
            var iterator=zip.entries();int count=0;long prefixCharacters=0;
            while(iterator.hasMoreElements()){
                ImportSource.checkCancelled(cancelled);
                if(++count>MAX_ENTRIES)throw new IOException("ZIP exceeds 131,072 entry limit");
                ZipEntry entry=iterator.nextElement();String name=checkedName(entry.getName());
                // Include directories in duplicate checking; case aliases are ambiguous on Windows.
                String canonical=entry.isDirectory()?name.substring(0,name.length()-1):name;
                if(entries.putIfAbsent(canonical,entry)!=null)throw new IOException("Duplicate ZIP path: "+name);
                String[] segments=canonical.split("/");String path="";
                for(String segment:segments){
                    path=path.isEmpty()?segment:path+"/"+segment;
                    String lower=path.toLowerCase(Locale.ROOT),previous=paths.get(lower);
                    if(previous==null){
                        prefixCharacters+=path.length();
                        if(prefixCharacters>MAX_PREFIX_CHARACTERS||paths.size()>=MAX_PATH_PREFIXES)
                            throw new IOException("ZIP path metadata exceeds import memory limit");
                        paths.put(lower,path);
                    }
                    if(previous!=null&&!previous.equals(path))throw new IOException("Case-conflicting ZIP paths: "+name);
                }
                if(entry.isDirectory())continue;
                files.add(canonical);
                if(name.equals("level.dat"))roots.add("");
                else if(segments.length==2&&segments[1].equals("level.dat"))roots.add(segments[0]+"/");
            }
            for(String path:files){int slash=path.indexOf('/');while(slash>=0){
                if(files.contains(path.substring(0,slash)))throw new IOException("ZIP file is also a directory: "+path);
                slash=path.indexOf('/',slash+1);
            }}
            if(roots.size()!=1)throw new IOException(roots.isEmpty()?"ZIP must contain level.dat at its root or in one top-level world folder":"ZIP contains multiple saved worlds; select an unambiguous archive");
            prefix=roots.getFirst()+dimensionRegionPath+"/";
            var names=new ArrayList<String>();
            for(var item:entries.entrySet()){
                String name=item.getKey();if(!name.startsWith(prefix)||item.getValue().isDirectory())continue;
                String file=name.substring(prefix.length());if(file.indexOf('/')>=0)continue;
                if(file.endsWith(".mca")){
                    ImportSource.checkRegionName(file);checkedSize(item.getValue(),MAX_REGION_BYTES);
                    if(names.size()>=ImportSource.MAX_REGIONS)throw new IOException("Import exceeds 65,536 region-file limit");
                    names.add(file);
                }else if(file.endsWith(".mcc"))checkedSize(item.getValue(),ReadOnlyRegionFile.MAX_COMPRESSED_BYTES);
            }
            names.sort(String::compareTo);regions=List.copyOf(names);
            if(regions.isEmpty())throw new IOException("No Anvil region files for the current dimension in ZIP: "+dimensionRegionPath);
        }catch(IOException|RuntimeException failure){try{zip.close();}catch(IOException close){failure.addSuppressed(close);}throw failure;}
    }

    @Override public List<String> regions(){return regions;}
    @Override public ImportSource.Region openRegion(String name)throws IOException{
        if(closed)throw new IOException("ZIP source is closed");
        ImportSource.checkCancelled(cancelled);ImportSource.checkRegionName(name);
        ZipEntry entry=entries.get(prefix+name);if(entry==null||entry.isDirectory())return null;
        CachedRegion cached=cache.get(name);
        if(cached==null){
            long size=checkedSize(entry,MAX_REGION_BYTES);
            makeRoom(size);
            if(temporaryDirectory==null)temporaryDirectory=Files.createTempDirectory("farfield-import-").toRealPath();
            // name is independently validated and contains no path separators. No ZIP path is extracted.
            Path path=temporaryDirectory.resolve(name);
            try(var output=Files.newOutputStream(path,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
                copy(entry,output,MAX_REGION_BYTES);
            }catch(IOException|RuntimeException failure){try{Files.deleteIfExists(path);}catch(IOException cleanup){failure.addSuppressed(cleanup);}throw failure;}
            cached=new CachedRegion(path,size);cache.put(name,cached);cachedBytes+=size;
        }
        ReadOnlyRegionFile reader=new ReadOnlyRegionFile(cached.path,this::externalChunk);
        cached.readers++;CachedRegion owned=cached;
        return new ImportSource.Region(reader,()->owned.readers--);
    }

    private byte[] externalChunk(int x,int z)throws IOException{
        ZipEntry entry=entries.get(prefix+"c."+x+"."+z+".mcc");
        if(entry==null||entry.isDirectory())throw new IOException("Missing external chunk stream in ZIP");
        long size=checkedSize(entry,ReadOnlyRegionFile.MAX_COMPRESSED_BYTES);
        if(size==0)throw new IOException("Empty external chunk stream in ZIP");
        var output=new ByteArrayOutputStream((int)size);copy(entry,output,ReadOnlyRegionFile.MAX_COMPRESSED_BYTES);
        return output.toByteArray();
    }
    private void makeRoom(long requested)throws IOException{
        var iterator=cache.entrySet().iterator();
        while((cachedBytes+requested>MAX_TEMP_BYTES||cache.size()>=MAX_CACHED_REGIONS)&&iterator.hasNext()){
            var item=iterator.next();var cached=item.getValue();if(cached.readers!=0)continue;
            Files.delete(cached.path);cachedBytes-=cached.bytes;iterator.remove();
        }
        if(cachedBytes+requested>MAX_TEMP_BYTES||cache.size()>=MAX_CACHED_REGIONS)
            throw new IOException("ZIP temporary region budget exhausted by open readers");
    }
    private void copy(ZipEntry entry,OutputStream output,long limit)throws IOException{
        long expected=checkedSize(entry,limit),written=0;var crc=new CRC32();byte[] buffer=new byte[64*1024];
        try(var input=zip.getInputStream(entry)){
            int n;while((n=input.read(buffer))!=-1){
                ImportSource.checkCancelled(cancelled);written+=n;
                if(written>limit||written>expected)throw new IOException("ZIP entry exceeds its declared size or import limit: "+entry.getName());
                output.write(buffer,0,n);crc.update(buffer,0,n);
            }
        }
        ImportSource.checkCancelled(cancelled);
        if(written!=expected||crc.getValue()!=entry.getCrc())throw new IOException("ZIP entry size/checksum mismatch: "+entry.getName());
    }

    @Override public void close()throws IOException{
        if(closed)return;closed=true;IOException failure=null;
        try{zip.close();}catch(IOException error){failure=error;}
        for(var cached:cache.values())try{Files.deleteIfExists(cached.path);}catch(IOException error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        cache.clear();cachedBytes=0;
        if(temporaryDirectory!=null)try{Files.deleteIfExists(temporaryDirectory);}catch(IOException error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        if(failure!=null)throw failure;
    }
    // Package-private diagnostics let pure tests verify cleanup and bounded ownership without exposing files to game code.
    Path temporaryDirectory(){return temporaryDirectory;}
    long cachedBytes(){return cachedBytes;}
    int cachedRegions(){return cache.size();}

    private static long checkedSize(ZipEntry entry,long limit)throws IOException{
        if(entry.getMethod()!=ZipEntry.STORED&&entry.getMethod()!=ZipEntry.DEFLATED)throw new IOException("Unsupported ZIP compression method");
        long size=entry.getSize();if(size<0||size>limit)throw new IOException("ZIP entry exceeds "+limit+" byte limit: "+entry.getName());
        return size;
    }
    private static String checkedName(String name)throws IOException{
        if(name.isEmpty()||name.length()>2048||name.startsWith("/")||name.indexOf('\\')>=0||name.indexOf(':')>=0)
            throw new IOException("Unsafe ZIP path: "+name);
        String body=name.endsWith("/")?name.substring(0,name.length()-1):name;
        String[] segments=body.split("/",-1);
        if(segments.length>MAX_PATH_DEPTH)throw new IOException("ZIP path nesting exceeds 32 levels");
        for(String segment:segments){
            if(segment.isEmpty()||segment.equals(".")||segment.equals("..")||segment.endsWith(".")||segment.endsWith(" "))
                throw new IOException("Unsafe ZIP path: "+name);
            for(int i=0;i<segment.length();i++)if(Character.isISOControl(segment.charAt(i)))throw new IOException("Unsafe ZIP path");
        }
        return name;
    }

    /** Bound ZipFile's eager central-directory allocation before constructing it, including ZIP64 archives. */
    private static void checkCentralDirectory(Path archive)throws IOException{
        try(var file=FileChannel.open(archive,StandardOpenOption.READ)){
            long size=file.size();int tailSize=(int)Math.min(size,65_557);if(tailSize<22)throw new IOException("Truncated ZIP archive");
            ByteBuffer tail=ByteBuffer.allocate(tailSize).order(ByteOrder.LITTLE_ENDIAN);readFully(file,tail,size-tailSize);int end=-1;
            for(int i=tailSize-22;i>=0;i--)if(tail.getInt(i)==0x06054b50&&i+22+Short.toUnsignedInt(tail.getShort(i+20))==tailSize){end=i;break;}
            if(end<0)throw new IOException("ZIP end record is missing");
            if(tail.getShort(end+4)!=0||tail.getShort(end+6)!=0)throw new IOException("Split ZIP archives are unsupported");
            long count=Short.toUnsignedInt(tail.getShort(end+10)),countOnDisk=Short.toUnsignedInt(tail.getShort(end+8));
            long bytes=Integer.toUnsignedLong(tail.getInt(end+12)),offset=Integer.toUnsignedLong(tail.getInt(end+16));
            if(count==65535||bytes==0xffffffffL||offset==0xffffffffL){
                long endOffset=size-tailSize+end;if(endOffset<20)throw new IOException("Missing ZIP64 locator");
                var locator=ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);readFully(file,locator,endOffset-20);
                if(locator.getInt(0)!=0x07064b50||locator.getInt(4)!=0||locator.getInt(16)!=1)throw new IOException("Invalid or split ZIP64 archive");
                long zip64Offset=locator.getLong(8);if(zip64Offset<0||zip64Offset>endOffset-76)throw new IOException("Invalid ZIP64 directory offset");
                var zip64=ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);readFully(file,zip64,zip64Offset);
                if(zip64.getInt(0)!=0x06064b50||zip64.getLong(4)<44||zip64.getInt(16)!=0||zip64.getInt(20)!=0)throw new IOException("Invalid ZIP64 end record");
                countOnDisk=zip64.getLong(24);count=zip64.getLong(32);bytes=zip64.getLong(40);offset=zip64.getLong(48);
            }
            if(count<0||count>MAX_ENTRIES||count!=countOnDisk||bytes<0||bytes>MAX_DIRECTORY_BYTES||offset<0||offset>size-bytes)
                throw new IOException("ZIP central directory exceeds import limits or is invalid");
        }
    }
    private static void readFully(FileChannel file,ByteBuffer buffer,long offset)throws IOException{
        while(buffer.hasRemaining()){int n=file.read(buffer,offset);if(n<=0)throw new IOException("Truncated ZIP directory");offset+=n;}
    }
}
