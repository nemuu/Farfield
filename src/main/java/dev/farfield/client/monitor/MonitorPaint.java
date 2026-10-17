package dev.farfield.client.monitor;

import java.util.Locale;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

final class MonitorPaint {
    static final int BG=0xff171c23,PANEL=0xff202731,INSET=0xff111820,LINE=0xff37424f,TEXT=0xffedf1f6,
            SUB=0xffacb8c6,ACCENT=0xff83cdbd,GPU=0xffa5b9ef,WARN=0xffe9b969;
    private MonitorPaint() {}
    static Component t(String key,Object... args) { return Component.translatable("farfield.monitor."+key,args); }
    static String mib(long bytes) { return Long.toString(Math.max(0,bytes)/1048576); }
    static String memory(long used,long budget) { return mib(used)+" / "+mib(budget)+" MiB"; }
    static String age(long nanos) { return String.format(Locale.ROOT,"%.1f s",Math.max(0,nanos)/1e9); }
    static String count(long value) { return String.format(Locale.ROOT,"%,d",value); }
    static Component completed(MonitorSnapshot s) { return t("progress.completed",count(s.terrain().completedNodes())); }
    static Component executing(MonitorSnapshot s) { return t("progress.executing",s.terrain().executingTasks()); }
    static Component loaded(MonitorSnapshot s) { return t("loaded",s.loadedChunks()<0?"—":count(s.loadedChunks())); }
    static Component visibleDistance(boolean includeLoading) {
        var config=dev.farfield.client.FarFieldClient.currentConfig();
        int nativeDistance=net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance();
        return includeLoading?t("distances",config.effectiveVisibleDistanceChunks(nativeDistance),config.effectiveDistanceChunks(nativeDistance)):
                t("visible",config.effectiveVisibleDistanceChunks(nativeDistance));
    }
    static Component work(MonitorSnapshot s) {
        var t=s.terrain();var g=s.geometry();
        if(s.memory().pressured())return t("heap.state."+s.memory().reason());
        if(s.state()==MonitorSnapshot.State.BUDGET)return t("wait.budget",t.cpuWaiting(),g.refinement().budgetGroups());
        if(t.readErrors()>0)return t("row.error",t.readErrors());
        if(t.loads()>0)return t("row.read",t.loads());
        if(t.rebuilds()>0)return t("row.rebuild",t.rebuilds());
        if(g.uploads()>0)return t("row.upload",g.uploads());
        if(t.captureQueued()>0)return t("wait.capture",t.captureQueued());
        if(g.migrations()>0)return t("wait.migration",g.migrations());
        return t("reason."+s.state().name().toLowerCase(Locale.ROOT));
    }
    static int tone(MonitorSnapshot.State state) { return switch(state) { case READ_ERROR,BUDGET,SOURCE_UNKNOWN->WARN;default->ACCENT; }; }
    static void meter(GuiGraphicsExtractor g,int x,int y,int width,long used,long max,int color) {
        g.fill(x,y,x+width,y+3,INSET);
        int pixels=max<=0?0:(int)Math.clamp((double)used/max*width,0,width);
        if(pixels>0)g.fill(x,y,x+pixels,y+3,color);
    }
    static void text(GuiGraphicsExtractor g,Font font,Component text,int x,int y,int color,int maxWidth) {
        // Cached component glyphs are clipped, never rebuilt or measured by scanning terrain.
        g.enableScissor(x,y,x+Math.max(1,maxWidth),y+font.lineHeight+1);
        g.text(font,text,x,y,color,false);g.disableScissor();
    }
    static final class FlatButton extends Button {
        private final Font font;
        private final boolean primary;
        private int messageWidth;
        FlatButton(Font font,int x,int y,int width,int height,Component message,OnPress press,boolean primary) {
            super(x,y,width,height,message,press,DEFAULT_NARRATION);this.font=font;this.primary=primary;messageWidth=font.width(message);
        }
        @Override public void setMessage(Component message) { super.setMessage(message);if(font!=null)messageWidth=font.width(message); }
        @Override protected void extractContents(GuiGraphicsExtractor g,int mouseX,int mouseY,float delta) {
            int fill=primary&&active?ACCENT:isHoveredOrFocused()?LINE:PANEL;
            g.fill(getX(),getY(),getX()+getWidth(),getY()+getHeight(),fill);
            if(isFocused())g.outline(getX(),getY(),getWidth(),getHeight(),ACCENT);
            g.enableScissor(getX()+2,getY(),getX()+getWidth()-2,getY()+getHeight());
            g.text(font,getMessage(),getX()+(getWidth()-messageWidth)/2,
                    getY()+(getHeight()-font.lineHeight)/2,active?(primary?BG:TEXT):SUB,false);
            g.disableScissor();
        }
    }
}
