package dev.farfield.server.client;

import dev.farfield.client.monitor.PregenMonitor;
import dev.farfield.monitor.Pregeneration;
import dev.farfield.server.protocol.Packets;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

/** Instantiated only when the optional client monitor API exists. Main-thread calls only. */
final class PregenerationBridge implements PregenMonitor.Remote {
    private long token;
    private Object connection;
    private CompletableFuture<Pregeneration.Snapshot> pending;
    private final java.util.function.Supplier<ClientReceiver> receiver;
    PregenerationBridge(java.util.function.Supplier<ClientReceiver> receiver){this.receiver=receiver;PregenMonitor.registerRemote(this);}
    public boolean available(){var c=Minecraft.getInstance().getConnection();return c!=null&&c.hasChannel(Packets.PregenQuery.TYPE);}
    public CompletableFuture<Pregeneration.Snapshot> request(){
        if(pending!=null)pending.cancel(false);
        connection=Minecraft.getInstance().getConnection();
        pending=new CompletableFuture<>();
        if(!available()){pending.completeExceptionally(new IllegalStateException("No progress channel"));return pending;}
        token++;var c=Minecraft.getInstance().getConnection();
        ClientPacketDistributor.sendToServer(c.hasChannel(Packets.PregenQueryV2.TYPE)&&c.hasChannel(Packets.PregenReportV2.TYPE)?new Packets.PregenQueryV2(token):new Packets.PregenQuery(token));return pending;
    }
    void receive(Packets.PregenReportV2 report){
        if(pending!=null&&report.token()==token&&connection==Minecraft.getInstance().getConnection()){
            var value=report.snapshot();var current=receiver.get();
            var reception=current==null?null:current.reception(value.supply());
            pending.complete(new Pregeneration.Snapshot(value.tasks(),value.truncated(),value.manual(),value.supply(),reception));pending=null;connection=null;
        }
    }
    void receive(Packets.PregenReport report){
        if(pending!=null&&report.token()==token&&connection==Minecraft.getInstance().getConnection()){
            pending.complete(report.snapshot());pending=null;connection=null;
        }
    }
    void logout(){if(pending!=null)pending.cancel(false);pending=null;connection=null;}
}
