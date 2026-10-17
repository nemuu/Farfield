package dev.farfield.server;

import dev.farfield.monitor.ChunkyProgressReader;
import dev.farfield.monitor.Pregeneration;
import dev.farfield.server.generation.GenerationService;
import java.util.ArrayList;
import net.neoforged.fml.ModList;

/** Server-thread, request-driven cache shared by viewers. No tick hook or task listener. */
final class PregenerationMonitor implements AutoCloseable {
    private final ChunkyProgressReader chunky=ModList.get().isLoaded("chunky")?new ChunkyProgressReader(PregenerationMonitor.class.getClassLoader()):null;
    private Pregeneration.Snapshot snapshot=Pregeneration.Snapshot.EMPTY;
    private long nextSample;
    private long samples;
    Pregeneration.Snapshot sample(GenerationService service) {
        long now=System.nanoTime();if(now<nextSample)return snapshot;
        var tasks=new ArrayList<Pregeneration.Task>();
        tasks.add(service==null?Pregeneration.Task.unavailable("farfield"):service.pregeneration());
        boolean truncated=false;
        if(chunky!=null){var part=chunky.sample();tasks.addAll(part.tasks());truncated=part.truncated();}
        snapshot=new Pregeneration.Snapshot(tasks,truncated,service==null?null:service.manualDetails(),null,null);nextSample=now+1_000_000_000L;samples++;return snapshot;
    }
    @Override public void close(){if(chunky!=null)chunky.close();snapshot=Pregeneration.Snapshot.EMPTY;}
}
