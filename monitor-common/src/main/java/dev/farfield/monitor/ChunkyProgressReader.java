package dev.farfield.monitor;

import java.lang.reflect.*;
import java.util.*;

/** Optional Chunky 1.5 adapter. No listeners, disk reads, task starts or periodic work. */
public final class ChunkyProgressReader implements AutoCloseable {
    private static final int LIMIT=16;
    private final ClassLoader modLoader;
    private Access access;
    private boolean incompatible;
    public ChunkyProgressReader(){this(ChunkyProgressReader.class.getClassLoader());}
    /** A nested library's loader cannot see mods in NeoForge's child module layer. */
    public ChunkyProgressReader(ClassLoader modLoader){this.modLoader=Objects.requireNonNull(modLoader);}
    public Pregeneration.Snapshot sample() {
        if(incompatible)return new Pregeneration.Snapshot(List.of(Pregeneration.Task.unavailable("chunky")),false);
        try {
            if(access==null)access=new Access(modLoader);
            Object chunky=access.provider.invoke(null);
            if(chunky==null)return new Pregeneration.Snapshot(List.of(Pregeneration.Task.unavailable("chunky")),false);
            var active=(Map<?,?>)access.active.invoke(chunky);
            Object loader=access.loader.invoke(chunky);
            // These properties are updated in place by Chunky. Read scalar fields, never
            // reconstruct a GenerationTask (CSV/world iterators can scan files or chunks).
            var properties=(Map<?,?>)access.savedProperties.get(loader);
            var worlds=(List<?>)access.worlds.invoke(access.server.invoke(chunky));
            var result=new ArrayList<Pregeneration.Task>();var retained=new HashSet<String>();
            for(var entry:active.entrySet()) {
                if(result.size()==LIMIT)break;
                String name=entry.getKey().toString();retained.add(name);
                result.add(access.read(name,entry.getValue(),true));
            }
            int inspected=0;boolean truncated=active.size()>LIMIT;
            for(Object world:worlds) {
                if(inspected++>=LIMIT){truncated=true;break;}
                String name=(String)access.worldName.invoke(world);
                if(retained.contains(name)||!properties.containsKey(name))continue;
                if(result.size()==LIMIT){truncated=true;break;}
                result.add(savedTask(name,(Properties)properties.get(name)));
            }
            if(result.isEmpty())result.add(Pregeneration.Task.idle("chunky"));
            return new Pregeneration.Snapshot(result,truncated);
        }catch(ReflectiveOperationException|RuntimeException|LinkageError failure){
            incompatible=true;
            System.getLogger("FarField pregeneration").log(System.Logger.Level.WARNING,"Chunky progress is unavailable; generation is unaffected",failure);
            return new Pregeneration.Snapshot(List.of(Pregeneration.Task.unavailable("chunky")),false);
        }
    }
    @Override public void close(){access=null;}
    /** Chunky 1.5 Selection/iterator totals, including skipped positions, without iterator creation. */
    static Pregeneration.Task savedTask(String name,Properties properties){
        try {
            String pattern,shape,radius,z,count,stopped;
            synchronized(properties){
                pattern=properties.getProperty("pattern","region");shape=properties.getProperty("shape","square");
                radius=properties.getProperty("radius","500");z=properties.getProperty("radius-z",radius);
                count=properties.getProperty("chunks","0");stopped=properties.getProperty("cancelled","false");
            }
            boolean rectangular=shape.equals("rectangle")||shape.equals("ellipse")||shape.equals("oval");
            // These totals require scanning external data. Live tasks still expose their total.
            if(pattern.equals("world")||pattern.equals("csv")&&!rectangular)return unavailable(name);
            long dx=diameter(radius),dz=rectangular||pattern.equals("loop")?diameter(z):dx;
            long total=Math.multiplyExact(dx,dz),done=Long.parseLong(count);
            if(done<0||done>total)return unavailable(name);
            var state=done==total?Pregeneration.State.COMPLETE:Boolean.parseBoolean(stopped)?Pregeneration.State.CANCELLED:Pregeneration.State.PAUSED;
            // Chunky's terminal flag also covers natural termination with a stale saved count.
            // Keep the last reported remaining count, and do not invent a cancelled-chunk count.
            return new Pregeneration.Task("chunky",boundedName(name),state,done,total,0,0,-1);
        }catch(RuntimeException badData){return unavailable(name);}
    }
    private static long diameter(String value){
        double radius=Double.parseDouble(value),chunks=Math.ceil(radius/16);
        if(!Double.isFinite(radius)||radius<0||chunks>(Integer.MAX_VALUE-1)/2)throw new IllegalArgumentException("Invalid radius");
        return 2*(long)chunks+1;
    }
    private static String boundedName(String name){return name.length()>128?name.substring(0,128):name;}
    private static Pregeneration.Task unavailable(String name){return new Pregeneration.Task("chunky",boundedName(name),Pregeneration.State.UNAVAILABLE,0,0,0,0,-1);}
    private static final class Access {
        final Method provider,active,loader,server,worlds,worldName,count,iterator,total,cancelled;
        final Field savedProperties;
        Access(ClassLoader cl)throws ReflectiveOperationException {
            var c=Class.forName("org.popcraft.chunky.Chunky",false,cl);
            var task=Class.forName("org.popcraft.chunky.GenerationTask",false,cl);
            var world=Class.forName("org.popcraft.chunky.platform.World",false,cl);
            var taskLoader=Class.forName("org.popcraft.chunky.util.TaskLoader",false,cl);
            provider=Class.forName("org.popcraft.chunky.ChunkyProvider",false,cl).getMethod("get");
            active=c.getMethod("getGenerationTasks");loader=c.getMethod("getTaskLoader");server=c.getMethod("getServer");
            worlds=Class.forName("org.popcraft.chunky.platform.Server",false,cl).getMethod("getWorlds");worldName=world.getMethod("getName");
            savedProperties=taskLoader.getDeclaredField("tasks");savedProperties.setAccessible(true);
            count=task.getMethod("getCount");iterator=task.getMethod("getChunkIterator");cancelled=task.getMethod("isCancelled");
            total=Class.forName("org.popcraft.chunky.iterator.ChunkIterator",false,cl).getMethod("total");
        }
        Pregeneration.Task read(String name,Object task,boolean running)throws ReflectiveOperationException {
            long maximum=((Number)total.invoke(iterator.invoke(task))).longValue();
            long done=Math.clamp(((Number)count.invoke(task)).longValue(),0,Math.max(0,maximum));
            boolean stopped=(boolean)cancelled.invoke(task);
            var state=maximum>0&&done>=maximum?Pregeneration.State.COMPLETE:running?Pregeneration.State.RUNNING:
                    stopped?Pregeneration.State.CANCELLED:Pregeneration.State.PAUSED;
            // Cancellation is terminal work, not successful completion.
            return new Pregeneration.Task("chunky",boundedName(name),state,done,Math.max(0,maximum),0,0,-1);
        }
    }
}
