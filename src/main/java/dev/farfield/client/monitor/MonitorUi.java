package dev.farfield.client.monitor;

import com.mojang.blaze3d.platform.InputConstants;
import dev.farfield.client.FarFieldClient;
import java.util.Arrays;
import java.util.function.Supplier;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;

/** Only input events remain registered while OFF. HUD listeners belong to a removable owner. */
public final class MonitorUi {
    private static IEventBus bus;
    private static KeyMapping key;
    private static KeyEvent consumed;
    private static Hud hud;
    private static int corner;
    private static long hudSamples,hudDraws;
    private MonitorUi() {}
    public static void register(IEventBus modBus,IEventBus gameBus) {
        bus=gameBus;modBus.addListener(MonitorUi::keys);
        gameBus.addListener(MonitorUi::started);
        gameBus.addListener(MonitorUi::keyPressed);
        gameBus.addListener(MonitorUi::mousePressed);
    }
    private static void keys(RegisterKeyMappingsEvent event) {
        key=new KeyMapping("key.farfield.monitor",InputConstants.Type.KEYBOARD,
                InputConstants.KEY_F8,KeyMapping.Category.MISC);
        event.register(key);
    }
    private static void started(net.neoforged.neoforge.client.event.lifecycle.ClientStartedEvent event) {
        var mc=Minecraft.getInstance();if(key==null||!key.isDefault())return;
        boolean conflict=Arrays.stream(mc.options.keyMappings).anyMatch(k->k!=key&&k.getKey().equals(key.getKey())&&k.getKeyModifier()==key.getKeyModifier());
        if(!conflict)return;
        // Respect an explicit saved binding, including a user-selected conflict.
        var options=mc.gameDirectory.toPath().resolve("options.txt");
        try {if(java.nio.file.Files.isRegularFile(options)&&java.nio.file.Files.readString(options).contains("key_key.farfield.monitor:"))return;}
        catch(java.io.IOException ignored){return;}
        key.setKey(InputConstants.UNKNOWN);KeyMapping.resetMapping();
    }
    private static void keyPressed(InputEvent.Key event) {
        if(event.getKeyEvent()==consumed){consumed=null;return;}
        if(event.getAction()!=InputConstants.PRESS||!matches(event.getKeyEvent()))return;
        var mc=Minecraft.getInstance();
        if(mc.gui.screen()!=null)return;
        if(hud!=null&&event.getKeyEvent().hasShiftDown())stopHud();else open(null);
    }
    private static void mousePressed(InputEvent.MouseButton.Post event) {
        if(key==null||event.getAction()!=InputConstants.PRESS||key.getKey().getType()!=InputConstants.Type.MOUSE
                ||key.getKey().getValue()!=event.getButton()||!key.getKeyModifier().isActive(key.getKeyConflictContext())
                ||Minecraft.getInstance().gui.screen()!=null)return;
        if(hud!=null&&(event.getModifiers()&InputConstants.MOD_SHIFT)!=0)stopHud();else open(null);
    }
    static boolean matches(KeyEvent event) { return key!=null&&key.matches(event)&&key.getKeyModifier().isActive(key.getKeyConflictContext()); }
    static void consume(KeyEvent event) { consumed=event; }
    public static void open(Screen parent) { stopHud();Minecraft.getInstance().gui.setScreen(new MonitorScreen(parent)); }
    public static void open(Screen parent,java.util.function.BiConsumer<dev.farfield.client.FarFieldConfig,dev.farfield.client.FarFieldConfig> applied) {
        stopHud();Minecraft.getInstance().gui.setScreen(new MonitorScreen(parent,applied));
    }
    public static void stopHud() {
        if(hud==null)return;
        Hud old=hud;hud=null;bus.unregister(old);old.close();
    }
    static void showHud() {
        stopHud();if(Minecraft.getInstance().level==null)return;
        hud=new Hud();bus.register(hud);
    }
    static int corner() { return corner; }
    static void nextCorner() { corner=(corner+1)%4; }
    static Component keyLabel() { return key==null?Component.literal("F8"):key.getTranslatedKeyMessage(); }
    public static boolean hudActive() { return hud!=null; }
    public static long hudSamples() { return hudSamples; }
    public static long hudDraws() { return hudDraws; }
    static boolean visible() {
        var mc=Minecraft.getInstance();return !mc.gui.hud.isHidden()&&mc.getWindow().isFocused()&&mc.gui.overlay()==null;
    }
    private static final class Hud {
        private final MonitorSession session=new MonitorSession(MonitorSession.Mode.HUD);
        private final PregenMonitor pregeneration=new PregenMonitor();
        private java.util.List<Component> pregenLines=java.util.List.of();
        private final Supplier<MonitorSnapshot> source=FarFieldClient::monitorSnapshot;
        private Component state=MonitorPaint.t("waiting"),cpu=Component.empty(),gpu=Component.empty(),work=Component.empty(),progress=Component.empty(),loaded=Component.empty(),distance=Component.empty(),hint=Component.empty();
        private int width=230;
        @SubscribeEvent public void draw(RenderGuiEvent.Post event) {
            var mc=Minecraft.getInstance();
            if(mc.level==null){stopHud();return;}
            if(!visible()||mc.gui.screen()!=null||mc.gui.hud.getDebugOverlay().showDebugScreen()){pregeneration.update(System.nanoTime(),false);return;}
            long now=System.nanoTime();boolean progressChanged=pregeneration.update(now,true);
            boolean sampled=session.sample(now,true,source);
            if(sampled){
                hudSamples++;var data=session.snapshot();
                state=MonitorPaint.t("state."+data.state().name().toLowerCase(java.util.Locale.ROOT));
                cpu=MonitorPaint.t("hud.cpu",MonitorPaint.memory(data.terrain().bytes(),data.terrain().budget()));
                gpu=MonitorPaint.t("hud.gpu",MonitorPaint.memory(data.geometry().bytes(),data.geometry().budget()));
                work=MonitorPaint.work(data);
                progress=MonitorPaint.completed(data).copy().append("  ·  ").append(MonitorPaint.executing(data));
                loaded=MonitorPaint.loaded(data);
                distance=MonitorPaint.visibleDistance(true);
                hint=MonitorPaint.t("hud.hint",keyLabel());
            }
            if(sampled||progressChanged){
                pregenLines=PregenText.hud(pregeneration);
                width=Math.min(mc.getWindow().getGuiScaledWidth()-16,Math.max(200,
                        Math.max(mc.font.width(distance),Math.max(mc.font.width(loaded),Math.max(mc.font.width(progress),Math.max(mc.font.width(work),Math.max(Math.max(mc.font.width(state),mc.font.width(cpu)),Math.max(mc.font.width(gpu),mc.font.width(hint)))))))+20));
                for(var line:pregenLines)width=Math.min(mc.getWindow().getGuiScaledWidth()-16,Math.max(width,mc.font.width(line)+20));
            }
            var g=event.getGuiGraphics();int x=corner%2==0?g.guiWidth()-width-8:8;
            int height=122+pregenLines.size()*13;
            int y=corner<2?8:Math.max(8,g.guiHeight()-height-44); // Leave the hotbar clear.
            g.fill(x,y,x+width,y+height,MonitorPaint.BG);g.fill(x,y,x+2,y+height,MonitorPaint.ACCENT);
            MonitorPaint.text(g,mc.font,state,x+9,y+8,MonitorPaint.ACCENT,width-18);
            MonitorPaint.text(g,mc.font,loaded,x+9,y+22,MonitorPaint.ACCENT,width-18);
            MonitorPaint.text(g,mc.font,cpu,x+9,y+37,MonitorPaint.TEXT,width-18);
            MonitorPaint.text(g,mc.font,gpu,x+9,y+49,MonitorPaint.TEXT,width-18);
            MonitorPaint.text(g,mc.font,work,x+9,y+63,MonitorPaint.TEXT,width-18);
            MonitorPaint.text(g,mc.font,progress,x+9,y+77,MonitorPaint.ACCENT,width-18);
            MonitorPaint.text(g,mc.font,distance,x+9,y+91,MonitorPaint.ACCENT,width-18);
            for(int i=0;i<pregenLines.size();i++)MonitorPaint.text(g,mc.font,pregenLines.get(i),x+9,y+105+i*13,MonitorPaint.ACCENT,width-18);
            MonitorPaint.text(g,mc.font,hint,x+9,y+106+pregenLines.size()*13,MonitorPaint.SUB,width-18);hudDraws++;
        }
        @SubscribeEvent public void unloaded(LevelEvent.Unload event) { if(event.getLevel().isClientSide())stopHud(); }
        @SubscribeEvent public void logout(ClientPlayerNetworkEvent.LoggingOut event) { stopHud(); }
        void close() { session.close();pregeneration.close();pregenLines=java.util.List.of();state=cpu=gpu=work=progress=loaded=distance=hint=Component.empty(); }
    }
}
