package dev.farfield.client.monitor;

import dev.farfield.monitor.ChunkyProgressReader;
import dev.farfield.monitor.Pregeneration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.ModList;

/** Optional integration. Only a visible panel/HUD owns and advances a sampler. */
public final class PregenMonitor implements AutoCloseable {
    public interface Remote {
        boolean available();
        CompletableFuture<Pregeneration.Snapshot> request();
    }
    private static Remote remote;
    private final PregenPoller poller;
    public static void registerRemote(Remote value){remote=value;}
    public PregenMonitor(){
        var mc=Minecraft.getInstance();
        if(mc.level==null){poller=null;return;}
        if(remote!=null&&remote.available()){
            var source=remote;poller=new PregenPoller(source::request,()->{});return;
        }
        var server=mc.getSingleplayerServer();
        boolean chunky=ModList.get().isLoaded("chunky"),oldAddon=ModList.get().isLoaded("farfield_server");
        if(server==null||(!chunky&&!oldAddon)){poller=null;return;}
        // Chunky alone in singleplayer needs no server companion. The reader stays on the server thread.
        var reader=chunky?new ChunkyProgressReader(PregenMonitor.class.getClassLoader()):null;
        poller=new PregenPoller(()->{
            var result=new CompletableFuture<Pregeneration.Snapshot>();
            server.execute(()->{
                if(result.isCancelled())return;
                try{
                    var tasks=new ArrayList<Pregeneration.Task>();
                    if(oldAddon)tasks.add(Pregeneration.Task.unavailable("farfield"));
                    var part=reader==null?Pregeneration.Snapshot.EMPTY:reader.sample();tasks.addAll(part.tasks());
                    result.complete(new Pregeneration.Snapshot(tasks,part.truncated()));
                }catch(RuntimeException failure){result.completeExceptionally(failure);}
            });
            return result;
        },()->{if(reader!=null)server.execute(reader::close);});
    }
    public boolean available(){return poller!=null;}
    public boolean update(long now,boolean visible){return poller!=null&&poller.update(now,visible);}
    public Pregeneration.Snapshot snapshot(){return poller==null?Pregeneration.Snapshot.EMPTY:poller.snapshot();}
    PregenRates.Value rates(){return poller==null?PregenRates.Value.UNKNOWN:poller.rates();}
    public boolean unavailable(){return poller!=null&&poller.unavailable();}
    @Override public void close(){if(poller!=null)poller.close();}
}
