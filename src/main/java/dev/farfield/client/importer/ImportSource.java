package dev.farfield.client.importer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** A resolved source description. Opening it, reading it, and closing it belong to the reader thread. */
public final class ImportSource {
    static final int MAX_REGIONS=65_536;
    static final Pattern REGION_NAME=Pattern.compile("r\\.(-?[0-9]+)\\.(-?[0-9]+)\\.mca");
    private final Path location;
    private final String zipRegionPath;

    private ImportSource(Path location,String zipRegionPath){this.location=location;this.zipRegionPath=zipRegionPath;}

    public static ImportSource directory(Path directory)throws IOException{
        Path real=directory.toRealPath();
        if(!Files.isDirectory(real))throw new IOException("Region source is not a directory");
        return new ImportSource(real,null);
    }
    static ImportSource archive(Path archive,String regionPath){return new ImportSource(archive,regionPath);}
    @Override public String toString(){return zipRegionPath==null?location.toString():location+" ["+zipRegionPath+"]";}

    Opened open(BooleanSupplier cancelled)throws IOException{
        checkCancelled(cancelled);
        if(zipRegionPath!=null)return new ZipImportSource(location,zipRegionPath,cancelled);
        var names=new ArrayList<String>();
        try(var paths=Files.newDirectoryStream(location,"r.*.*.mca")){
            for(Path path:paths){
                checkCancelled(cancelled);
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
                if(names.size()>=MAX_REGIONS)throw new IOException("Import exceeds 65,536 region-file limit");
                names.add(path.getFileName().toString());
            }
        }catch(java.nio.file.DirectoryIteratorException failure){throw failure.getCause();}
        names.sort(String::compareTo);List<String> regions=List.copyOf(names);
        if(regions.isEmpty())throw new IOException("No Anvil region files found in source");
        return new Opened(){
            public List<String> regions(){return regions;}
            public Region openRegion(String name)throws IOException{
                checkCancelled(cancelled);checkRegionName(name);
                Path path=location.resolve(name);
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return null;
                return new Region(new ReadOnlyRegionFile(path),()->{});
            }
            public void close(){}
        };
    }

    interface Opened extends AutoCloseable {
        List<String> regions();
        /** Missing halo regions are unknown, not synthesized air. */
        Region openRegion(String name)throws IOException;
        @Override void close()throws IOException;
    }
    static final class Region implements AutoCloseable {
        private final ReadOnlyRegionFile reader;
        private final Runnable release;
        private boolean closed;
        Region(ReadOnlyRegionFile reader,Runnable release){this.reader=reader;this.release=release;}
        ReadOnlyRegionFile reader(){return reader;}
        @Override public void close()throws IOException{
            if(closed)return;closed=true;
            try{reader.close();}finally{release.run();}
        }
    }
    static void checkCancelled(BooleanSupplier cancelled)throws InterruptedIOException{
        if(cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException("World import cancelled");
    }
    static void checkRegionName(String name)throws IOException{
        var match=REGION_NAME.matcher(name);
        if(!match.matches())throw new IOException("Invalid region filename: "+name);
        try{
            int x=Integer.parseInt(match.group(1)),z=Integer.parseInt(match.group(2));
            if(!name.equals("r."+x+"."+z+".mca"))throw new IOException("Noncanonical region filename: "+name);
            Math.addExact(Math.multiplyExact(x,512),511);Math.addExact(Math.multiplyExact(z,512),511);
        }catch(IllegalArgumentException|ArithmeticException invalid){throw new IOException("Region coordinates overflow",invalid);}
    }
}
