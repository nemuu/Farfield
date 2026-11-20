package dev.farfield.server.client;

import dev.farfield.server.FarFieldServer;
import dev.farfield.server.protocol.Packets;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.network.event.RegisterClientPayloadHandlersEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

@Mod(value=FarFieldServer.MOD_ID,dist=Dist.CLIENT)
public final class FarFieldServerClient {
    private ClientReceiver receiver;
    private PregenerationBridge progress;
    public FarFieldServerClient(IEventBus bus){
        bus.addListener(this::handlers);
        // The optional companion remains usable on a client without FarField, with no terrain requests.
        if(ModList.get().isLoaded("farfield")){
            try{
                Class.forName("dev.farfield.client.monitor.PregenMonitor",false,getClass().getClassLoader());
                progress=new PregenerationBridge(()->receiver);
                NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut event)->progress.logout());
            }catch(ReflectiveOperationException|LinkageError incompatible){FarFieldServer.LOGGER.debug("Optional pregeneration monitor unavailable");}
            try{
                var api=Class.forName("dev.farfield.api.remote.FarFieldRemoteAccess",false,getClass().getClassLoader());
                if(api.getField("API_VERSION").getInt(null)<3){
                    FarFieldServer.LOGGER.warn("FarField Server requires remote API v3; update FarField to use remote terrain");return;
                }
                receiver=new ClientReceiver();NeoForge.EVENT_BUS.addListener(this::tick);NeoForge.EVENT_BUS.addListener(this::frame);
                NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.lifecycle.ClientStoppingEvent event)->receiver.shutdown());
            }catch(ReflectiveOperationException|LinkageError incompatible){FarFieldServer.LOGGER.warn("FarField Server requires a FarField build with remote API v3; remote terrain disabled",incompatible);}
        }
    }
    private void handlers(RegisterClientPayloadHandlersEvent event){
        event.register(Packets.PregenReport.TYPE,(p,c)->{if(progress!=null)progress.receive(p);});
        event.register(Packets.PregenReportV2.TYPE,(p,c)->{if(progress!=null)progress.receive(p);});
        event.register(Packets.World.TYPE,(p,c)->{if(receiver!=null)receiver.world(p);});
        event.register(Packets.WorldV2.TYPE,(p,c)->{if(receiver!=null)receiver.world(p);});
        event.register(Packets.Retire.TYPE,(p,c)->{if(receiver!=null)receiver.retire(p);});
        event.register(Packets.Offer.TYPE,(p,c)->{if(receiver!=null)receiver.offer(p);});
        event.register(Packets.Fragment.TYPE,(p,c)->{if(receiver!=null)receiver.fragment(p);});
        event.register(Packets.CoarseOffer.TYPE,(p,c)->{if(receiver!=null)receiver.coarseOffer(p);});
        event.register(Packets.PreviewOffer.TYPE,(p,c)->{if(receiver!=null)receiver.previewOffer(p);});
        event.register(Packets.PreviewInfo.TYPE,(p,c)->{if(receiver!=null)receiver.previewInfo(p);});
        event.register(Packets.CoarseFragment.TYPE,(p,c)->{if(receiver!=null)receiver.coarseFragment(p);});
        event.register(Packets.CoarseUnknown.TYPE,(p,c)->{if(receiver!=null)receiver.coarseUnknown(p);});
    }
    private void tick(ClientTickEvent.Post event){receiver.tick();}
    private void frame(RenderFrameEvent.Post event){receiver.frame();}
}
