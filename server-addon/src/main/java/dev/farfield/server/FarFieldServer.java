package dev.farfield.server;

import com.mojang.logging.LogUtils;
import dev.farfield.server.generation.GenerationService;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import dev.farfield.server.protocol.Packets;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;

@Mod(FarFieldServer.MOD_ID)
public final class FarFieldServer {
    public static final String MOD_ID = "farfield_server";
    public static final Logger LOGGER = LogUtils.getLogger();
    private GenerationService service;
    private volatile ServerStreams streams;
    private static volatile FarFieldServer instance;
    private PregenerationMonitor progress;

    public FarFieldServer(IEventBus modBus) {
        FastDefaults.applySavedConfig();
        instance=this;
        modBus.addListener(this::payloads);
        NeoForge.EVENT_BUS.addListener(this::start);
        NeoForge.EVENT_BUS.addListener(this::stop);
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener(this::commands);
    }
    private void start(ServerStartedEvent event) {
        progress=new PregenerationMonitor();
        try {
            service = new GenerationService(event.getServer());
            streams=new ServerStreams(event.getServer(),service);
            LOGGER.info("FarField server ready: {}",service.settings());
        } catch (Exception error) { LOGGER.error("Cannot open FarField server source identity; generation disabled", error); }
    }
    private void stop(ServerStoppingEvent event) {
        if (progress != null) { progress.close(); progress = null; }
        if (streams != null) { LOGGER.info("FarField final streams: {}", streams.status()); streams.close(); streams = null; }
        if (service != null) { service.close(); service = null; }
        dev.farfield.server.worldgen.FeatureFastPaths.clearAll();
        dev.farfield.server.worldgen.SurfacePruning.clearAll();
    }
    private void tick(ServerTickEvent.Post event) { if(streams!=null)streams.tick();if (service != null) service.tick(); }
    public static void changed(ServerLevel level,int x,int z){var owner=instance;if(owner!=null){var streams=owner.streams;if(streams!=null)streams.changed(level,x,z);}}
    /** Change notifications by source (light, block, untracked save), reported with farfield.server.trace. */
    public static final java.util.concurrent.atomic.AtomicLongArray CHANGES=new java.util.concurrent.atomic.AtomicLongArray(3);
    public static final int LIGHT=0,BLOCK=1,SAVE=2;
    public static void changed(ServerLevel level,int x,int z,int source){CHANGES.incrementAndGet(source);changed(level,x,z);}
    public static void trackedSave(ServerLevel level,int x,int z){
        var s=level.getServer();
        if(!s.isSameThread()){if(!s.isStopped())s.execute(()->{if(s.isSameThread())trackedSave(level,x,z);});return;}
        var owner=instance;if(owner!=null){var streams=owner.streams;if(streams!=null)streams.trackedSave(level,x,z);}
    }
    public static void saved(ServerLevel level,int x,int z){
        var s=level.getServer();
        if(!s.isSameThread()){if(!s.isStopped())s.execute(()->{if(s.isSameThread())saved(level,x,z);});return;}
        var owner=instance;if(owner!=null){var streams=owner.streams;if(streams!=null)streams.saved(level,x,z);}
    }
    private void payloads(RegisterPayloadHandlersEvent event){
        var registrar=event.registrar("1").optional();
        registrar.playToServer(Packets.PregenQuery.TYPE,Packets.PregenQuery.CODEC,(packet,context)->{
            if(progress==null||!(context.player() instanceof ServerPlayer player)||!player.connection.hasChannel(Packets.PregenReport.TYPE))return;
            // All viewers share a one-second snapshot. Reply to a fresh screen/HUD request
            // immediately even when the previous view just queried; dropping it causes timeouts.
            net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(player,new Packets.PregenReport(packet.token(),progress.sample(service)));
        });
        registrar.playToClient(Packets.PregenReport.TYPE,Packets.PregenReport.CODEC);
        registrar.playToServer(Packets.PregenQueryV2.TYPE,Packets.PregenQueryV2.CODEC,(packet,context)->{
            if(progress==null||!(context.player() instanceof ServerPlayer player)||!player.connection.hasChannel(Packets.PregenReportV2.TYPE))return;
            var value=progress.sample(service);
            var report=new dev.farfield.monitor.Pregeneration.Snapshot(value.tasks(),value.truncated(),value.manual(),streams==null?null:streams.supply(player),null);
            net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(player,new Packets.PregenReportV2(packet.token(),report));
        });
        registrar.playToClient(Packets.PregenReportV2.TYPE,Packets.PregenReportV2.CODEC);
        registrar.playToServer(Packets.Hello.TYPE,Packets.Hello.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.hello(player,packet);});
        registrar.playToServer(Packets.HelloV2.TYPE,Packets.HelloV2.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.hello(player,packet);});
        registrar.playToServer(Packets.CacheHints.TYPE,Packets.CacheHints.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.hints(player,packet);});
        registrar.playToServer(Packets.ViewDemand.TYPE,Packets.ViewDemand.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.demand(player,packet);});
        registrar.playToServer(Packets.ViewReady.TYPE,Packets.ViewReady.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.viewReady(player,packet);});
        registrar.playToServer(Packets.DetailSources.TYPE,Packets.DetailSources.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.detailSources(player,packet);});
        registrar.playToServer(Packets.Receipt.TYPE,Packets.Receipt.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.receipt(player,packet);});
        registrar.playToServer(Packets.CoarseReceipt.TYPE,Packets.CoarseReceipt.CODEC,(packet,context)->{if(streams!=null&&context.player() instanceof ServerPlayer player)streams.coarseReceipt(player,packet);});
        registrar.playToClient(Packets.World.TYPE,Packets.World.CODEC);
        registrar.playToClient(Packets.WorldV2.TYPE,Packets.WorldV2.CODEC);
        registrar.playToClient(Packets.Retire.TYPE,Packets.Retire.CODEC);
        registrar.playToClient(Packets.Offer.TYPE,Packets.Offer.CODEC);
        registrar.playToClient(Packets.Fragment.TYPE,Packets.Fragment.CODEC);
        registrar.playToClient(Packets.CoarseOffer.TYPE,Packets.CoarseOffer.CODEC);
        registrar.playToClient(Packets.PreviewOffer.TYPE,Packets.PreviewOffer.CODEC);
        registrar.playToClient(Packets.PreviewInfo.TYPE,Packets.PreviewInfo.CODEC);
        registrar.playToClient(Packets.CoarseFragment.TYPE,Packets.CoarseFragment.CODEC);
        registrar.playToClient(Packets.CoarseUnknown.TYPE,Packets.CoarseUnknown.CODEC);
    }

    private void commands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("farfieldserver")
                .requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
                .then(Commands.literal("status").executes(context -> {
                    context.getSource().sendSuccess(() -> Component.literal(service == null ? "Generation unavailable" : service.status()+" streams="+streams.status()), false); return 1;
                }))
                .then(Commands.literal("pause").executes(context -> control(context.getSource(), "pause")))
                .then(Commands.literal("resume").executes(context -> control(context.getSource(), "resume")))
                .then(Commands.literal("cancel").executes(context -> control(context.getSource(), "cancel")))
                .then(Commands.literal("task")
                    .then(Commands.literal("status").executes(c->{c.getSource().sendSuccess(()->Component.literal(service==null?"Generation unavailable":service.taskDescription()),false);return 1;}))
                    .then(Commands.literal("pause").executes(c->taskControl(c.getSource(),"pause")))
                    .then(Commands.literal("resume").executes(c->taskControl(c.getSource(),"resume")))
                    .then(Commands.literal("cancel").executes(c->taskControl(c.getSource(),"cancel"))))
                .then(Commands.literal("reset-source").executes(context -> {
                    if(service==null)return 0;
                    var source=context.getSource();var server=source.getServer();var subscribers=streams.subscribers();
                    streams.close();streams=null;service.close();service=null;
                    try{
                        dev.farfield.server.storage.SourceIdentity.resetWorld(server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT));
                        service=new GenerationService(server);streams=new ServerStreams(server,service);
                        subscribers.forEach((player,radius)->{if(player.connection.hasChannel(Packets.HelloV2.TYPE))streams.hello(player,new Packets.HelloV2(radius));else streams.hello(player,new Packets.Hello(radius));});
                        source.sendSuccess(()->Component.literal("FarField source identity reset; terrain preserved, clients rebuilding their source caches"),true);return 1;
                    }catch(Exception error){LOGGER.error("Cannot reset FarField source",error);source.sendFailure(Component.literal("Source reset failed; see server log"));return 0;}
                }))
                .then(GenerateCommand.create(this::generate)));
    }
    private int generate(CommandSourceStack source, ChunkPos center, int radius) {
        if (service == null) { source.sendFailure(Component.literal("Generation unavailable")); return 0; }
        try {
            if (!service.offer(source.getLevel(), center.x(), center.z(), radius)) {
                source.sendFailure(Component.literal("A manual task already exists: "+service.taskDescription()+". Cancel it first with /farfieldserver task cancel; no new work accepted"));
                return 0;
            }
            int diameter = 2 * radius + 1;
            source.sendSuccess(() -> Component.literal("Task created; centerChunk=[" + center.x() + ", " + center.z()
                    + "], radius=" + radius + " chunks, area=" + diameter + "x" + diameter
                    + " columns, total=" + ((long) diameter * diameter)
                    + ". Streaming from the center; use status for manualCompleted/manualRemaining"), false);
            return 1;
        } catch (IllegalArgumentException error) {
            source.sendFailure(Component.literal(error.getMessage()));
            return 0;
        }
    }
    private int control(net.minecraft.commands.CommandSourceStack source, String action) {
        if (service == null) { source.sendFailure(Component.literal("Generation unavailable")); return 0; }
        try{if (action.equals("cancel")) service.cancel(); else service.pause(action.equals("pause"));}
        catch(IllegalArgumentException failure){source.sendFailure(Component.literal(failure.getMessage()));return 0;}
        source.sendSuccess(() -> Component.literal("Global control: "+service.status()), false); return 1;
    }
    private int taskControl(CommandSourceStack source,String action){
        if(service==null){source.sendFailure(Component.literal("Generation unavailable"));return 0;}
        try{if(action.equals("cancel"))service.taskCancel();else service.taskPause(action.equals("pause"));}
        catch(IllegalArgumentException failure){source.sendFailure(Component.literal(failure.getMessage()));return 0;}
        source.sendSuccess(()->Component.literal("Manual task: "+service.taskDescription()),false);return 1;
    }
}
