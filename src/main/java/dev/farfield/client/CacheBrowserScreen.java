package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.client.cache.CacheIdentityLabel;
import dev.farfield.client.cache.CacheRetention;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** On-demand disk catalog; all scanning and deletion stay off the client thread. */
public final class CacheBrowserScreen extends Screen {
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("yyyy-MM-dd",Locale.ROOT)
            .withZone(ZoneId.systemDefault());
    private record Row(CacheRetention.Entry entry,String label){}
    private final Screen parent;
    private List<Row> rows=List.of();
    private boolean started,busy;
    private int page;
    private Component status=Component.translatable("farfield.cache.browser.loading");

    public CacheBrowserScreen(Screen parent){super(Component.translatable("farfield.cache.browser.title"));this.parent=parent;}

    private Path root(){return minecraft.gameDirectory.toPath().resolve("farfield-cache");}

    @Override protected void init(){
        int perPage=rowsPerPage();
        page=Math.clamp(page,0,Math.max(0,(rows.size()-1)/perPage));
        int left=(width-Math.min(width-20,360))/2, panel=Math.min(width-20,360);
        for(int i=0;i<perPage;i++){
            int index=page*perPage+i;
            if(index>=rows.size())break;
            Row row=rows.get(index);
            var button=addRenderableWidget(Button.builder(Component.translatable(row.entry().inUse()
                            ? "farfield.cache.browser.in_use":"farfield.cache.browser.remove"),ignored->confirm(row))
                    .bounds(left+panel-76,40+i*38,76,20).build());
            button.active=!busy&&!row.entry().inUse()&&row.entry().bytes()>0;
        }
        int y=height-29, button=(panel-18)/4;
        var previous=addRenderableWidget(Button.builder(Component.literal("◀"),ignored->{page--;rebuildWidgets();})
                .bounds(left,y,button,20).build());
        previous.active=page>0&&!busy;
        var next=addRenderableWidget(Button.builder(Component.literal("▶"),ignored->{page++;rebuildWidgets();})
                .bounds(left+button+6,y,button,20).build());
        next.active=(page+1)*perPage<rows.size()&&!busy;
        var refresh=addRenderableWidget(Button.builder(Component.translatable("farfield.cache.browser.refresh"),ignored->refresh())
                .bounds(left+(button+6)*2,y,button,20).build());
        refresh.active=!busy;
        addRenderableWidget(Button.builder(Component.translatable("gui.done"),ignored->onClose())
                .bounds(left+(button+6)*3,y,panel-(button+6)*3,20).build());
        if(!started){started=true;refresh();}
    }

    private int rowsPerPage(){return Math.max(1,Math.min(6,(height-100)/38));}

    private void refresh(){
        if(busy)return;
        busy=true;status=Component.translatable("farfield.cache.browser.loading");rebuildWidgets();
        Path cacheRoot=root();Minecraft mc=minecraft;
        Thread.ofVirtual().name("FarField cache catalog").start(()->{
            try{
                var entries=CacheRetention.list(cacheRoot);
                var listed=new ArrayList<Row>(entries.size());
                for(var entry:entries)listed.add(new Row(entry,CacheIdentityLabel.display(cacheRoot,entry.identity())));
                mc.execute(()->{rows=List.copyOf(listed);busy=false;status=Component.translatable("farfield.cache.browser.count",rows.size());
                    if(mc.gui.screen()==this)rebuildWidgets();});
            }catch(Exception error){FarField.LOGGER.warn("Cannot list FarField caches",error);
                mc.execute(()->{busy=false;status=Component.translatable("farfield.cache.browser.failed");
                    if(mc.gui.screen()==this)rebuildWidgets();});}
        });
    }

    private void confirm(Row row){
        if(busy||row.entry().inUse())return;
        minecraft.gui.setScreen(new ConfirmScreen(confirmed->{
            minecraft.gui.setScreen(this);
            if(confirmed)remove(row);
        },Component.translatable("farfield.cache.browser.confirm_title"),
                Component.translatable("farfield.cache.browser.confirm_message",row.label()),
                Component.translatable("farfield.cache.browser.remove"),Component.translatable("gui.cancel")){
            @Override protected void setInitialFocus(){setInitialFocus(noButton);}
        });
    }

    private void remove(Row row){
        if(busy)return;
        busy=true;status=Component.translatable("farfield.cache.browser.removing");rebuildWidgets();
        Path cacheRoot=root();Minecraft mc=minecraft;
        Thread.ofVirtual().name("FarField cache cleanup").start(()->{
            try{
                long removed=CacheRetention.reclaim(cacheRoot,row.entry().identity(),row.entry().generation());
                var entries=CacheRetention.list(cacheRoot);
                var listed=new ArrayList<Row>(entries.size());
                for(var entry:entries)listed.add(new Row(entry,CacheIdentityLabel.display(cacheRoot,entry.identity())));
                mc.execute(()->{rows=List.copyOf(listed);busy=false;
                    status=Component.translatable("farfield.cache.browser.removed",format(removed));
                    if(mc.gui.screen()==this)rebuildWidgets();});
            }catch(Exception error){FarField.LOGGER.warn("Cannot remove FarField cache generation",error);
                mc.execute(()->{busy=false;status=Component.translatable("farfield.cache.browser.failed");
                    if(mc.gui.screen()==this)rebuildWidgets();});}
        });
    }

    private static String format(long bytes){return String.format(Locale.ROOT,"%.1f MiB",bytes/1048576.0);}
    @Override public void onClose(){minecraft.gui.setScreen(parent);}
    @Override public void extractRenderState(GuiGraphicsExtractor graphics,int mouseX,int mouseY,float delta){
        super.extractRenderState(graphics,mouseX,mouseY,delta);
        graphics.centeredText(font,title,width/2,12,0xffffffff);
        long total=0;for(Row row:rows)total+=row.entry().bytes();
        graphics.centeredText(font,Component.translatable("farfield.cache.browser.total",format(total)),width/2,25,0xffdddddd);
        int perPage=rowsPerPage(),left=(width-Math.min(width-20,360))/2,panel=Math.min(width-20,360);
        for(int i=0;i<perPage;i++){
            int index=page*perPage+i;if(index>=rows.size())break;
            Row row=rows.get(index);int y=43+i*38;
            var label=font.split(Component.literal(row.label()),Math.max(20,panel-84)).getFirst();
            graphics.text(font,label,left,y,0xffdddddd,true);
            String details=format(row.entry().bytes())+" · "+DATE.format(Instant.ofEpochMilli(row.entry().accessed()))
                    +" · "+row.entry().generation().substring(11,19);
            graphics.text(font,Component.literal(details),left,y+12,0xffaaaaaa,true);
        }
        graphics.centeredText(font,status,width/2,height-43,busy?0xffffff88:0xffdddddd);
    }
}
