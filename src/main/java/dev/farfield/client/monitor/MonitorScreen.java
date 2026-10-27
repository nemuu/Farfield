package dev.farfield.client.monitor;

import dev.farfield.FarField;
import dev.farfield.client.FarFieldClient;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** Native GUI workbench. Sampling and buffers exist only for the lifetime of this screen. */
public final class MonitorScreen extends Screen {
    public enum Page { OVERVIEW, DIAGNOSTICS, BUDGET, PREGEN, SUPPLY }
    private static final String[] ROWS={"read","rebuild","upload","cpu_wait","gpu_wait","error","source","completed","executing","loaded","coarse_coverage","coarse_refresh","detail_groups","coverage_budget","heap"};
    private static final RequestObservation.Stage[] OBSERVED={RequestObservation.Stage.READ,RequestObservation.Stage.SOURCE_REBUILD,
            RequestObservation.Stage.UPLOAD,RequestObservation.Stage.CPU_BUDGET,null,RequestObservation.Stage.READ_ERROR,RequestObservation.Stage.DERIVED_ABSENT,null,null,null,null,null,null,null,null};
    private static long totalSamples,totalDraws,totalObservations;
    private final Screen parent;
    private final java.util.function.BiConsumer<dev.farfield.client.FarFieldConfig,dev.farfield.client.FarFieldConfig> applied;
    private final Object openedLevel;
    private final BudgetDraft draft=new BudgetDraft(FarFieldClient.currentConfig());
    private final MonitorSession session=new MonitorSession(MonitorSession.Mode.PANEL);
    private final PregenMonitor pregeneration=new PregenMonitor();
    private List<PregenRow> pregenRows=List.of();
    private Component pregenEmpty=MonitorPaint.t("pregen.loading");
    private final Component pregenScope=MonitorPaint.t("pregen.scope");
    private final Component pregenUnavailable=MonitorPaint.t("pregen.unavailable"),pregenTruncated=MonitorPaint.t("pregen.truncated");
    private Component pregenPageLabel=Component.empty();
    private MonitorPaint.FlatButton pregenSummary,pregenPrevious,pregenNext;
    private int pregenPage,perPregenPage=1,pregenRowHeight=112,supplyPage;
    private List<FormattedCharSequence> supplyLines=List.of();
    private MonitorPaint.FlatButton supplyPrevious,supplyNext,previewToggle;
    private Component supplyPageLabel=Component.empty();
    private record PregenRow(dev.farfield.monitor.Pregeneration.Task task,Component title,Component state,Component counts,Component work,Component errors,Component area,Component identity,int stateWidth){}
    private final RequestObservation<LodNodeKey> observation=new RequestObservation<>();
    private final Supplier<MonitorSnapshot> source=FarFieldClient::monitorSnapshot;
    private final EnumMap<BudgetDraft.Field,EditBox> inputs=new EnumMap<>(BudgetDraft.Field.class);
    private final List<FieldRow> fields=new ArrayList<>();
    private final List<MonitorPaint.FlatButton> stageButtons=new ArrayList<>();
    private final Component[] metricLabels={MonitorPaint.t("cpu"),MonitorPaint.t("gpu"),MonitorPaint.t("nodes")};
    private final Component[] metricValues={Component.empty(),Component.empty(),Component.empty()};
    private final Component[] metricNotes={MonitorPaint.t("cpu_scope"),MonitorPaint.t("gpu_scope"),MonitorPaint.t("nodes_scope")};
    private final Component[] fieldLabels=new Component[BudgetDraft.Field.values().length];
    private Component context=Component.empty(),heading=Component.literal("FARFIELD"),state=MonitorPaint.t("waiting"),reason=Component.empty(),message=Component.empty(),draftStatus=Component.empty();
    private Component observationText=MonitorPaint.t("observation.none");
    private final Component chartTitle=MonitorPaint.t("trend"),cpuLegend=Component.literal("CPU"),gpuLegend=Component.literal("GPU");
    private final Component brand=Component.literal("FARFIELD"),percentFull=Component.literal("100%"),percentEmpty=Component.literal("0%"),timeStart=Component.literal("-60 s"),timeEnd=Component.literal("0 s");
    private final Component scope=MonitorPaint.t("scope"),suspended=MonitorPaint.t("suspended"),paused=MonitorPaint.t("paused"),unsaved=MonitorPaint.t("unsaved");
    private final Component cadence=MonitorPaint.t("cadence");
    private Component selectedLabel=Component.empty(),detailPageLabel=Component.empty();
    private List<FormattedCharSequence> detailLines=List.of();
    private RequestObservation.Result observed;
    private MonitorPaint.FlatButton applyButton,discardButton,detailPrevious,detailNext,completedButton,executingButton;
    private Page page=Page.OVERVIEW;
    private int left,top,panelWidth,panelHeight,bodyY,bodyHeight,innerWidth,budgetPage,diagnosticPage,selectedStage=-1;
    private int perBudgetPage=5,perDiagnosticPage=7,detailPage,metricLabelWidth;
    private boolean confirm,closed;
    private long nextObservation,observedEpoch=Long.MIN_VALUE;
    private record FieldRow(BudgetDraft.Field field,int x,int y,int width,Component label,Component unit) {}

    public MonitorScreen(Screen parent) { this(parent,(before,after)->{}); }
    public MonitorScreen(Screen parent,java.util.function.BiConsumer<dev.farfield.client.FarFieldConfig,dev.farfield.client.FarFieldConfig> applied) {
        super(MonitorPaint.t("title"));this.parent=parent;this.applied=applied;openedLevel=minecraft.level;
    }
    public Page page() { return page; }
    public void showPage(Page next) { if(page!=next){observation.clear();observed=null;observationText=MonitorPaint.t("observation.none");}page=next;selectedStage=-1;nextObservation=0;rebuildWidgets(); }
    public static long samples() { return totalSamples; }
    public static long draws() { return totalDraws; }
    public static long observations() { return totalObservations; }
    public MonitorSnapshot snapshot() { return session.snapshot(); }

    @Override protected void init() {
        panelWidth=Math.max(220,Math.min(600,width-16));panelHeight=Math.max(200,Math.min(366,height-12));
        left=(width-panelWidth)/2;top=(height-panelHeight)/2;innerWidth=panelWidth-24;bodyY=top+67;bodyHeight=panelHeight-108;
        inputs.clear();fields.clear();stageButtons.clear();applyButton=discardButton=detailPrevious=detailNext=completedButton=executingButton=null;
        pregenSummary=pregenPrevious=pregenNext=supplyPrevious=supplyNext=previewToggle=null;
        metricLabelWidth=0;for(var label:metricLabels)metricLabelWidth=Math.max(metricLabelWidth,font.width(label));
        if(confirm){
            button(MonitorPaint.t("keep"),left+12,top+panelHeight-34,innerWidth/2-4,b->{confirm=false;rebuildWidgets();},true);
            button(MonitorPaint.t("discard_close"),left+16+innerWidth/2,top+panelHeight-34,innerWidth/2-4,b->{draft.reset(FarFieldClient.currentConfig());finish(false);},false);
            detailLines=font.split(MonitorPaint.t("unsaved.body"),innerWidth);return;
        }
        button(MonitorPaint.t("close"),left+panelWidth-87,top+8,75,b->onClose(),false);
        int tabCount=pregeneration.available()?5:4,tabWidth=(innerWidth-(tabCount-1)*4)/tabCount,tab=0;
        for(var next:Page.values())if(next!=Page.PREGEN||pregeneration.available())
            button(MonitorPaint.t("tab."+next.name().toLowerCase(Locale.ROOT)),left+12+tab++*(tabWidth+4),top+39,tabWidth,b->showPage(next),page==next);
        if(page==Page.BUDGET)initBudget();else {
            button(MonitorPaint.t("corner."+MonitorUi.corner()),left+12,top+panelHeight-29,Math.min(136,innerWidth/2-3),b->{MonitorUi.nextCorner();b.setMessage(MonitorPaint.t("corner."+MonitorUi.corner()));},false);
            var hud=button(MonitorPaint.t("hud_only"),left+panelWidth-125,top+panelHeight-29,113,b->requestHud(),true);
            hud.active=minecraft.level!=null;
            if(page==Page.DIAGNOSTICS)initDiagnostics();
            else if(page==Page.PREGEN)initPregeneration();
            else if(page==Page.SUPPLY)initSupply();
            else {
                int progressY=bodyY+(innerWidth>=430||bodyHeight>=170?28:13),half=(innerWidth-6)/2;
                completedButton=button(MonitorPaint.t("progress.completed","—"),left+12,progressY,half,b->showProgress(7),false);
                executingButton=button(MonitorPaint.t("progress.executing","—"),left+18+half,progressY,half,b->showProgress(8),false);
                completedButton.setTooltip(Tooltip.create(MonitorPaint.t("explain.completed")));
                executingButton.setTooltip(Tooltip.create(MonitorPaint.t("explain.executing")));
                if(pregeneration.available()){
                    pregenSummary=addRenderableWidget(new MonitorPaint.FlatButton(font,left+12,top+panelHeight-46,innerWidth,14,
                            PregenText.summary(pregeneration),b->showPage(Page.PREGEN),false));
                    pregenSummary.setTooltip(Tooltip.create(MonitorPaint.t("pregen.help")));
                }
            }
        }
        refreshText();refreshPregeneration();
    }
    private MonitorPaint.FlatButton button(Component label,int x,int y,int w,net.minecraft.client.gui.components.Button.OnPress action,boolean primary) {
        return addRenderableWidget(new MonitorPaint.FlatButton(font,x,y,w,20,label,action,primary));
    }
    private void showProgress(int row) { showPage(Page.DIAGNOSTICS);selectedStage=row;detailPage=0;rebuildWidgets(); }
    private void initPregeneration(){
        pregenRowHeight=Math.min(112,Math.max(68,bodyHeight-25));perPregenPage=Math.max(1,(bodyHeight-25)/pregenRowHeight);
        var help=button(Component.literal("?"),left+12,bodyY+bodyHeight-21,20,b->{},false);
        help.setTooltip(Tooltip.create(MonitorPaint.t("pregen.help").copy().append("\n").append(MonitorPaint.t("pregen.task_help"))));
        pregenPrevious=button(Component.literal("<"),left+panelWidth-90,bodyY+bodyHeight-21,22,b->{pregenPage--;refreshPregeneration();},false);
        pregenNext=button(Component.literal(">"),left+panelWidth-36,bodyY+bodyHeight-21,22,b->{pregenPage++;refreshPregeneration();},false);
        pregenPrevious.setTooltip(Tooltip.create(MonitorPaint.t("pregen.help")));
    }
    private void refreshPregeneration(){
        if(!pregeneration.available())return;
        if(page==Page.SUPPLY)refreshSupply();
        if(pregenSummary!=null)pregenSummary.setMessage(PregenText.summary(pregeneration));
        pregenEmpty=MonitorPaint.t(pregeneration.unavailable()?"pregen.unavailable":"pregen.loading");
        if(page!=Page.PREGEN)return;
        var tasks=pregeneration.snapshot().tasks();
        int pages=Math.max(1,(tasks.size()+perPregenPage-1)/perPregenPage);
        pregenPage=Math.clamp(pregenPage,0,pages-1);
        pregenPageLabel=Component.literal(Integer.toString(pregenPage+1));
        if(pregenPrevious!=null){pregenPrevious.visible=pages>1;pregenPrevious.active=pregenPage>0;}
        if(pregenNext!=null){pregenNext.visible=pages>1;pregenNext.active=pregenPage+1<pages;}
        var rows=new ArrayList<PregenRow>();
        for(int i=pregenPage*perPregenPage;i<Math.min(tasks.size(),(pregenPage+1)*perPregenPage);i++){
            var task=tasks.get(i);var status=PregenText.state(task);
            var details=task.provider().equals("farfield")?pregeneration.snapshot().manual():null;
            var area=details==null?Component.empty():MonitorPaint.t("pregen.area",details.x(),details.z(),details.radius());
            var identity=details==null?Component.empty():MonitorPaint.t("pregen.identity",details.id().toString().substring(0,8),MonitorPaint.t("pregen.wait."+details.waiting().name().toLowerCase(Locale.ROOT)));
            rows.add(new PregenRow(task,PregenText.title(task),status,PregenText.counts(task),
                    MonitorPaint.t(task.provider().equals("chunky")&&task.state()!=dev.farfield.monitor.Pregeneration.State.RUNNING?"pregen.saved_work":"pregen.work",MonitorPaint.count(task.remaining()),task.inFlight()<0?"—":MonitorPaint.count(task.inFlight())),
                    MonitorPaint.t("pregen.errors",task.provider().equals("chunky")?"—":MonitorPaint.count(task.failed()),task.provider().equals("chunky")?"—":MonitorPaint.count(task.cancelled())),area,identity,font.width(status)));
        }
        pregenRows=List.copyOf(rows);
    }
    private int supplyLinesPerPage(){return Math.max(1,(bodyHeight-27)/12);}
    private void initSupply(){
        previewToggle=button(previewLabel(),left+12,bodyY+bodyHeight-21,Math.min(174,innerWidth-84),b->{
            try{var before=FarFieldClient.currentConfig();FarFieldClient.applyConfig(before.withSeedPreview(!before.seedPreview()));applied.accept(before,FarFieldClient.currentConfig());b.setMessage(previewLabel());refreshSupply();}
            catch(IOException error){FarField.LOGGER.warn("Cannot save seed preview setting",error);message=MonitorPaint.t("save_failed");}
        },false);
        previewToggle.setTooltip(Tooltip.create(MonitorPaint.t("preview.help")));
        supplyPrevious=button(Component.literal("<"),left+panelWidth-90,bodyY+bodyHeight-21,22,b->{supplyPage--;refreshSupply();},false);
        supplyNext=button(Component.literal(">"),left+panelWidth-36,bodyY+bodyHeight-21,22,b->{supplyPage++;refreshSupply();},false);
    }
    private void refreshSupply(){
        // Flatten translated arguments before wrapping so nested components share one line-breaking context.
        var lines=new ArrayList<FormattedCharSequence>();
        var snapshot=session.snapshot();
        if(snapshot!=null){
            var intake=snapshot.nativeIntake();
            for(var line:List.of(MonitorPaint.t("native.source",intake.loadedColumns(),intake.queuedSections()),
                    MonitorPaint.t("native.progress",intake.accepted(),intake.completed()),
                    MonitorPaint.t("native.saved",intake.storedSections(),intake.completeColumns()),
                    MonitorPaint.t("native.wait",intake.waiting(),intake.assembling(),MonitorPaint.mib(intake.bytes()),MonitorPaint.mib(intake.limit())),
                    MonitorPaint.t("native.gaps",intake.lostFirst(),intake.omitted(),intake.failures())))
                lines.addAll(font.split(Component.literal(line.getString()),innerWidth-16));
            for(var line:List.of(MonitorPaint.loaded(snapshot),MonitorPaint.t("coverage.detail",snapshot.geometry().admittedDetailGroups(),snapshot.geometry().deferredGroups()),
                    MonitorPaint.t("coverage.waits",snapshot.geometry().refinement().sourceGroups(),snapshot.geometry().refinement().budgetGroups(),snapshot.geometry().uploads()),
                    MonitorPaint.t("coverage.parents",MonitorPaint.mib(snapshot.geometry().refinement().fallbackBytes()),MonitorPaint.mib(snapshot.geometry().refinement().frontierBytes())),
                    MonitorPaint.t("coverage.budget",MonitorPaint.mib(snapshot.geometry().minimumCoverageBytes()),MonitorPaint.mib(snapshot.geometry().planningBudgetBytes()),MonitorPaint.mib(snapshot.geometry().coverageShortfall()))))
                lines.addAll(font.split(Component.literal(line.getString()),innerWidth-16));
        }
        String previewState=FarFieldClient.currentConfig().seedPreview()?SeedPreviewStatus.state().name().toLowerCase(Locale.ROOT):"off";
        if(snapshot!=null&&snapshot.work().sourceChanges()>=0){
            for(int seconds:new int[]{30,60}){var rate=session.workRate(seconds);
                var line=rate.known()?MonitorPaint.t("work.rate",seconds,String.format(Locale.ROOT,"%.1f",rate.source()),
                        String.format(Locale.ROOT,"%.1f",rate.adopted()),String.format(Locale.ROOT,"%+.1f",rate.backlog())):MonitorPaint.t("work.warming",seconds);
                lines.addAll(font.split(Component.literal(line.getString()),innerWidth-16));
            }
            lines.addAll(font.split(MonitorPaint.t("work.oldest",snapshot.work().oldestTicks()),innerWidth-16));
            lines.addAll(font.split(MonitorPaint.t("work.scope"),innerWidth-16));
        }
        if(previewToggle!=null)previewToggle.setMessage(previewLabel());
        lines.addAll(font.split(Component.literal(MonitorPaint.t("preview.status",MonitorPaint.t("preview.state."+previewState),FarFieldClient.seedPreviewNodes()).getString()),innerWidth-16));
        lines.addAll(font.split(MonitorPaint.t("preview.scope"),innerWidth-16));
        for(var line:PregenText.supply(pregeneration.snapshot(),pregeneration.rates()))lines.addAll(font.split(Component.literal(line.getString()),innerWidth-16));
        supplyLines=List.copyOf(lines);int pages=Math.max(1,(lines.size()+supplyLinesPerPage()-1)/supplyLinesPerPage());supplyPage=Math.clamp(supplyPage,0,pages-1);
        supplyPageLabel=Component.literal((supplyPage+1)+" / "+pages);
        if(supplyPrevious!=null){supplyPrevious.visible=pages>1;supplyPrevious.active=supplyPage>0;}
        if(supplyNext!=null){supplyNext.visible=pages>1;supplyNext.active=supplyPage+1<pages;}
    }
    private Component previewLabel(){return MonitorPaint.t(FarFieldClient.currentConfig().seedPreview()?"preview.disable":"preview.enable");}
    private void drawSupply(GuiGraphicsExtractor g){
        int x=left+12;g.fill(x,bodyY,x+innerWidth,bodyY+bodyHeight-26,MonitorPaint.PANEL);
        int from=supplyPage*supplyLinesPerPage(),end=Math.min(supplyLines.size(),from+supplyLinesPerPage());
        for(int i=from;i<end;i++)g.text(font,supplyLines.get(i),x+6,bodyY+5+(i-from)*12,i==0?MonitorPaint.ACCENT:MonitorPaint.TEXT,false);
        if(supplyPrevious!=null&&supplyPrevious.visible)MonitorPaint.text(g,font,supplyPageLabel,left+panelWidth-63,bodyY+bodyHeight-15,MonitorPaint.SUB,26);
    }
    private void initBudget() {
        int presetWidth=(innerWidth-8)/3;
        String[] names={"current","detail","maximum"};
        for(int i=0;i<3;i++){
            int preset=i;button(MonitorPaint.t("preset."+names[i]),left+12+i*(presetWidth+4),bodyY,presetWidth,b->{
                if(preset==0)draft.reset(FarFieldClient.currentConfig());else draft.preset(preset==2);message=Component.empty();rebuildWidgets();
            },false);
        }
        int columns=innerWidth>=430?2:1;
        int rows=Math.max(1,(bodyHeight-59)/35);perBudgetPage=Math.min(BudgetDraft.Field.values().length,rows*columns);
        budgetPage=Math.clamp(budgetPage,0,(BudgetDraft.Field.values().length-1)/perBudgetPage);
        int cellWidth=(innerWidth-(columns-1)*16)/columns;
        for(int i=0;i<perBudgetPage;i++){
            int index=budgetPage*perBudgetPage+i;if(index>=BudgetDraft.Field.values().length)break;
            var field=BudgetDraft.Field.values()[index];int x=left+12+(i%columns)*(cellWidth+16),y=bodyY+26+(i/columns)*35;
            Component label=MonitorPaint.t("field."+field.name().toLowerCase(Locale.ROOT));
            Component unit=MonitorPaint.t(field==BudgetDraft.Field.CPU||field==BudgetDraft.Field.GPU?"unit.mib":field==BudgetDraft.Field.DISTANCE||field==BudgetDraft.Field.VISIBLE_DISTANCE?"unit.chunks":field==BudgetDraft.Field.PIXELS?"unit.pixels":"unit.nodes");
            fields.add(new FieldRow(field,x,y,cellWidth,label,unit));
            int editWidth=cellWidth-83;
            var input=new EditBox(font,x+21,y+13,editWidth,18,label);
            input.setBordered(false);input.setTextShadow(false);input.setMaxLength(8);input.setValue(draft.text(field));
            input.setTooltip(Tooltip.create(MonitorPaint.t("field_hint."+field.name().toLowerCase(Locale.ROOT),field.min,field.max)));
            input.setResponder(value->{draft.set(field,value);message=Component.empty();validateDraft();});
            addRenderableWidget(input);inputs.put(field,input);
            button(Component.literal("−"),x,y+10,17,b->{draft.step(field,-1);input.setValue(draft.text(field));},false);
            button(Component.literal("+"),x+cellWidth-55,y+10,17,b->{draft.step(field,1);input.setValue(draft.text(field));},false);
        }
        if(perBudgetPage<BudgetDraft.Field.values().length){
            int pages=(BudgetDraft.Field.values().length-1)/perBudgetPage+1;
            var previous=button(Component.literal("<"),left+panelWidth-90,bodyY+bodyHeight-19,22,b->{budgetPage--;rebuildWidgets();},false);previous.active=budgetPage>0;
            var next=button(Component.literal(">"),left+panelWidth-36,bodyY+bodyHeight-19,22,b->{budgetPage++;rebuildWidgets();},false);next.active=budgetPage+1<pages;
        }
        int y=top+panelHeight-29,half=(innerWidth-6)/2;
        discardButton=button(MonitorPaint.t("discard"),left+12,y,half,b->{draft.reset(FarFieldClient.currentConfig());message=Component.empty();rebuildWidgets();},false);
        applyButton=button(MonitorPaint.t("apply"),left+18+half,y,half,b->save(),true);
        validateDraft();
    }
    private void validateDraft() {
        int changes=0;for(var field:BudgetDraft.Field.values())if(draft.changed(field))changes++;
        draftStatus=!draft.valid()?MonitorPaint.t("invalid"):changes==0?MonitorPaint.t("unchanged"):MonitorPaint.t("changes",changes);
        if(draft.valid()&&session.snapshot()!=null){var s=session.snapshot();
            if(draft.value(BudgetDraft.Field.CPU)*1048576L<s.terrain().bytes()||draft.value(BudgetDraft.Field.GPU)*1048576L<s.geometry().bytes()
                    ||draft.value(BudgetDraft.Field.NODES)>0&&draft.value(BudgetDraft.Field.NODES)<s.terrain().nonEmpty())draftStatus=MonitorPaint.t("lower_budget");
            if(s.memory().heapMax()>0&&draft.value(BudgetDraft.Field.CPU)*1048576L>s.memory().baseLimit())
                draftStatus=MonitorPaint.t("heap.draft",MonitorPaint.mib(s.memory().heapMax()),MonitorPaint.mib(s.memory().baseLimit()));
        }
        for(var entry:inputs.entrySet())entry.getValue().setTextColor(draft.valid(entry.getKey())?MonitorPaint.TEXT:MonitorPaint.WARN);
        for(var field:BudgetDraft.Field.values()) {
            Component label=MonitorPaint.t("field."+field.name().toLowerCase(Locale.ROOT));
            fieldLabels[field.ordinal()]=draft.changed(field)?MonitorPaint.t("field_changed",label,draft.originalValue(field)):label;
        }
        var distance=inputs.get(BudgetDraft.Field.DISTANCE);
        if(distance!=null&&draft.valid(BudgetDraft.Field.DISTANCE))distance.setTooltip(Tooltip.create(MonitorPaint.t("distance_blocks",draft.value(BudgetDraft.Field.DISTANCE)*16)));
        var visible=inputs.get(BudgetDraft.Field.VISIBLE_DISTANCE);
        if(visible!=null&&draft.valid())visible.setTooltip(Tooltip.create(MonitorPaint.t("visible_preview",
                draft.applyTo(FarFieldClient.currentConfig()).effectiveVisibleDistanceChunks(minecraft.options.getEffectiveRenderDistance()))
                .copy().append("\n").append(MonitorPaint.t("field_hint.visible_distance",8,2048))));
        if(applyButton!=null)applyButton.active=draft.valid()&&draft.dirty();
        if(discardButton!=null)discardButton.active=draft.dirty();
    }
    private void save() {
        if(!draft.valid()||!draft.dirty())return;
        try { var before=FarFieldClient.currentConfig();FarFieldClient.applyConfig(draft.applyTo(before));applied.accept(before,FarFieldClient.currentConfig());draft.reset(FarFieldClient.currentConfig());
            session.invalidate();message=MonitorPaint.t("saved");rebuildWidgets();
        }catch(IOException error){FarField.LOGGER.warn("Cannot save FarField monitor budget",error);message=MonitorPaint.t("save_failed");}
    }
    private void initDiagnostics() {
        if(selectedStage>=0){
            button(MonitorPaint.t("back"),left+12,bodyY+bodyHeight-22,85,b->{selectedStage=-1;rebuildWidgets();},false);
            detailPrevious=button(Component.literal("<"),left+panelWidth-108,bodyY+bodyHeight-22,22,b->{detailPage--;buildDetail();},false);
            detailNext=button(Component.literal(">"),left+panelWidth-36,bodyY+bodyHeight-22,22,b->{detailPage++;buildDetail();},false);
            buildDetail();return;
        }
        perDiagnosticPage=Math.max(1,Math.min(ROWS.length,(bodyHeight-37)/22));
        diagnosticPage=Math.clamp(diagnosticPage,0,(ROWS.length-1)/perDiagnosticPage);
        for(int i=0;i<perDiagnosticPage;i++){
            int row=diagnosticPage*perDiagnosticPage+i;if(row>=ROWS.length)break;
            stageButtons.add(button(rowLabel(row),left+12,bodyY+15+i*22,innerWidth,b->{selectedStage=row;detailPage=0;rebuildWidgets();},false));
        }
        if(perDiagnosticPage<ROWS.length){
            var previous=button(Component.literal("<"),left+panelWidth-63,bodyY+bodyHeight-20,22,b->{diagnosticPage--;rebuildWidgets();},false);previous.active=diagnosticPage>0;
            var next=button(Component.literal(">"),left+panelWidth-36,bodyY+bodyHeight-20,22,b->{diagnosticPage++;rebuildWidgets();},false);next.active=(diagnosticPage+1)*perDiagnosticPage<ROWS.length;
        }
    }
    private long rowCount(int row) {
        var s=session.snapshot();if(s==null)return 0;
        return switch(row) {case 0->s.terrain().loads();case 1->s.terrain().rebuilds();case 2->s.geometry().uploads();
            case 3->s.terrain().cpuWaiting();case 4->s.geometry().refinement().budgetGroups();case 5->s.terrain().readErrors();
            case 6->s.terrain().derivedAbsent();case 7->s.terrain().completedNodes();case 8->s.terrain().executingTasks();
            case 10->s.terrain().coarseCoverage();case 11->s.terrain().refreshingCoverage();case 12->s.geometry().admittedDetailGroups();
            case 13->(s.geometry().coverageShortfall()+1048575)/1048576;default->s.loadedChunks();};
    }
    private Component rowLabel(int row) {
        if(row==14){var s=session.snapshot();return s==null||s.memory().heapMax()<0?MonitorPaint.t("row.heap","—"):
                MonitorPaint.t("row.heap",MonitorPaint.memory(s.memory().heapUsed(),s.memory().heapMax()));}
        if(row==9)return session.snapshot()==null?MonitorPaint.t("loaded","—"):MonitorPaint.loaded(session.snapshot());
        return MonitorPaint.t("row."+ROWS[row],rowCount(row));
    }
    private void buildDetail() {
        if(selectedStage<0)return;
        var paragraphs=new ArrayList<Component>();paragraphs.add(MonitorPaint.t("explain."+ROWS[selectedStage]));
        if(selectedStage==9&&session.snapshot()!=null&&session.snapshot().loadedChunks()<0)
            paragraphs.add(MonitorPaint.t("loaded.unavailable"));
        if(selectedStage==8&&session.snapshot()!=null){var terrain=session.snapshot().terrain();
            paragraphs.add(MonitorPaint.t("executing_detail",terrain.ioActive(),terrain.cpuActive()));
        }
        if(selectedStage==4&&session.snapshot()!=null){var geometry=session.snapshot().geometry();
            paragraphs.add(MonitorPaint.t("geometry_detail",MonitorPaint.mib(geometry.allocated()),
                    MonitorPaint.mib(geometry.retired()),MonitorPaint.mib(geometry.dataCapacity()),geometry.migrations()));
        }
        if(selectedStage==13&&session.snapshot()!=null){var geometry=session.snapshot().geometry();
            paragraphs.add(MonitorPaint.t("coverage.budget",MonitorPaint.mib(geometry.minimumCoverageBytes()),MonitorPaint.mib(geometry.planningBudgetBytes()),MonitorPaint.mib(geometry.coverageShortfall())));
        }
        if(selectedStage==14&&session.snapshot()!=null){var memory=session.snapshot().memory();
            paragraphs.add(MonitorPaint.t("heap.state."+memory.reason()));
            paragraphs.add(MonitorPaint.t("heap.budget",MonitorPaint.mib(memory.requested()),MonitorPaint.mib(memory.effective())));
            paragraphs.add(MonitorPaint.t("heap.work",MonitorPaint.memory(memory.workBytes(),memory.workLimit()),MonitorPaint.mib(memory.metadataBytes())));
            paragraphs.add(MonitorPaint.t("heap.collected",memory.afterGc()<0?"—":MonitorPaint.mib(memory.afterGc())));
            var payloads=session.snapshot().payloads();
            paragraphs.add(MonitorPaint.t("heap.source",MonitorPaint.mib(payloads.sourceRetained()),MonitorPaint.mib(payloads.sourceLogical())));
            paragraphs.add(MonitorPaint.t("heap.upload",MonitorPaint.mib(payloads.uploadRetained()),MonitorPaint.mib(payloads.uploadLogical())));
            paragraphs.add(MonitorPaint.t("heap.metadata",MonitorPaint.mib(payloads.metadataEstimate())));
        }
        if(observed!=null&&OBSERVED[selectedStage]!=null){var stage=OBSERVED[selectedStage];
            paragraphs.add(MonitorPaint.t("observed_wait",observed.count(stage),MonitorPaint.age(observed.waitNanos(stage))));
            for(var example:observed.examples())if(example.stage()==stage){
                paragraphs.add(MonitorPaint.t("observation.example",example.key(),MonitorPaint.age(example.observedWaitNanos())));
                var c=example.context();if(c!=null){
                    paragraphs.add(MonitorPaint.t("observation.levels",c.currentLevel()<0?"—":"L"+c.currentLevel(),"L"+c.requestedLevel(),MonitorPaint.t("observation.source."+c.source())));
                    paragraphs.add(MonitorPaint.t("observation.revisions",c.sourceRevision()<0?"—":Long.toString(c.sourceRevision()),c.derivedRevision()<0?"—":Long.toString(c.derivedRevision())));
                }
            }
        }
        var lines=new ArrayList<FormattedCharSequence>();int limit=detailLinesPerPage();
        for(var paragraph:paragraphs){
            var part=font.split(paragraph,innerWidth);int used=lines.size()%limit;
            if(!lines.isEmpty()&&used>0){
                int padding=part.size()<=limit&&part.size()+1>limit-used?limit-used:1;
                for(int i=0;i<padding;i++)lines.add(FormattedCharSequence.EMPTY);
            }
            lines.addAll(part);
        }
        detailLines=lines;
        int pages=Math.max(1,(detailLines.size()+detailLinesPerPage()-1)/detailLinesPerPage());
        detailPage=Math.clamp(detailPage,0,pages-1);detailPageLabel=Component.literal((detailPage+1)+" / "+pages);
        if(detailPrevious!=null)detailPrevious.active=detailPage>0;
        if(detailNext!=null)detailNext.active=detailPage+1<pages;
        selectedLabel=rowLabel(selectedStage);
    }
    private int detailLinesPerPage(){return Math.max(1,(bodyHeight-50)/11+1);}
    @Override public void tick() {
        if(closed)return;
        if(minecraft.level!=openedLevel){draft.reset(FarFieldClient.currentConfig());finish(false);return;}
        boolean visible=MonitorUi.visible()&&!confirm;
        if(!visible){observation.clear();observed=null;nextObservation=0;}
        long now=System.nanoTime();
        if(pregeneration.update(now,visible))refreshPregeneration();
        if(session.sample(now,visible,source)){totalSamples++;refreshText();}
        if(visible&&page==Page.DIAGNOSTICS&&now>=nextObservation&&session.snapshot()!=null){
            if(observedEpoch!=session.snapshot().epoch()){observation.clear();observedEpoch=session.snapshot().epoch();}
            observed=FarFieldClient.monitorRequests(observation);totalObservations++;
            nextObservation=now+1_000_000_000L;
            observationText=MonitorPaint.t(observed.partial()?"observation.partial":"observation.complete",observed.inspected(),observed.visible());
            buildDetail();
        }
    }
    private void refreshText() {
        var s=session.snapshot();if(s==null)return;
        state=MonitorPaint.t("state."+s.state().name().toLowerCase(Locale.ROOT));
        reason=MonitorPaint.work(s);
        if(completedButton!=null)completedButton.setMessage(MonitorPaint.completed(s));
        if(executingButton!=null)executingButton.setMessage(MonitorPaint.executing(s));
        metricValues[0]=Component.literal(MonitorPaint.memory(s.terrain().bytes(),s.terrain().budget()));
        metricValues[1]=Component.literal(MonitorPaint.memory(s.geometry().bytes(),s.geometry().budget()));
        var config=FarFieldClient.currentConfig();
        metricValues[2]=config.maxResidentTiles()==0?MonitorPaint.t("nodes_auto",s.terrain().nonEmpty())
                :Component.literal(s.terrain().nonEmpty()+" / "+s.terrain().nodeLimit());
        metricNotes[2]=config.maxResidentTiles()==0?MonitorPaint.t("nodes_auto_scope"):MonitorPaint.t("nodes_scope");
        heading=brand.copy().append(" · ").append(MonitorPaint.visibleDistance(false));
        var supply=pregeneration.snapshot().supply();if(supply!=null&&innerWidth>=430)heading=heading.copy().append(" · ").append(MonitorPaint.t("supply.distance",supply.radius()));
        context=MonitorPaint.loaded(s);
        if(innerWidth>=430)context=context.copy().append("  ·  ").append(MonitorPaint.t("context",
                minecraft.level==null?"—":minecraft.level.dimension().identifier().toString(),config.effectiveDistanceChunks(minecraft.options.getEffectiveRenderDistance()),config.lodPixels()));
        for(int i=0;i<stageButtons.size();i++){int row=diagnosticPage*perDiagnosticPage+i;stageButtons.get(i).setMessage(rowLabel(row));}
        if(page==Page.BUDGET)validateDraft();
        if(selectedStage>=0)buildDetail();
    }
    @Override public void extractBackground(GuiGraphicsExtractor g,int mouseX,int mouseY,float delta) {
        // Explicitly avoid Screen's default full-screen blur and panorama work.
        g.fill(left,top,left+panelWidth,top+panelHeight,MonitorPaint.BG);
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mouseX,int mouseY,float delta) {
        if(closed)return;totalDraws++;
        int x=left+12;
        if(confirm){
            MonitorPaint.text(g,font,unsaved,x,top+22,MonitorPaint.WARN,innerWidth);
            int y=top+45;for(var line:detailLines){if(y>top+panelHeight-50)break;g.text(font,line,x,y,MonitorPaint.TEXT,false);y+=12;}
            super.extractRenderState(g,mouseX,mouseY,delta);return;
        }
        MonitorPaint.text(g,font,heading,x,top+12,MonitorPaint.TEXT,innerWidth-85);
        MonitorPaint.text(g,font,context,x,top+28,MonitorPaint.ACCENT,innerWidth);
        g.horizontalLine(left+12,left+panelWidth-12,top+62,MonitorPaint.LINE);
        if(page==Page.OVERVIEW)drawOverview(g);
        else if(page==Page.DIAGNOSTICS)drawDiagnostics(g);
        else if(page==Page.PREGEN)drawPregeneration(g);
        else if(page==Page.SUPPLY)drawSupply(g);
        else drawBudget(g);
        if(pregenSummary!=null)pregenSummary.visible=MonitorUi.visible()&&!minecraft.isPaused()&&message.getString().isEmpty();
        if(!MonitorUi.visible())MonitorPaint.text(g,font,suspended,x,top+panelHeight-42,MonitorPaint.WARN,innerWidth);
        else if(minecraft.isPaused())MonitorPaint.text(g,font,paused,x,top+panelHeight-42,MonitorPaint.WARN,innerWidth);
        else if(!message.getString().isEmpty())MonitorPaint.text(g,font,message,x,top+panelHeight-42,MonitorPaint.ACCENT,innerWidth);
        else if(page==Page.OVERVIEW&&pregenSummary==null)MonitorPaint.text(g,font,cadence,x,top+panelHeight-42,MonitorPaint.SUB,innerWidth);
        else if(page==Page.PREGEN)MonitorPaint.text(g,font,pregenScope,x,top+panelHeight-42,MonitorPaint.SUB,innerWidth);
        super.extractRenderState(g,mouseX,mouseY,delta);
    }
    private void drawOverview(GuiGraphicsExtractor g) {
        int x=left+12;var s=session.snapshot();
        int tone=s==null?MonitorPaint.SUB:MonitorPaint.tone(s.state());
        MonitorPaint.text(g,font,state,x,bodyY,tone,innerWidth);
        boolean wide=innerWidth>=430;
        if(wide||bodyHeight>=170)MonitorPaint.text(g,font,reason,x,bodyY+14,MonitorPaint.SUB,innerWidth);
        int y=bodyY+(wide||bodyHeight>=170?54:37),cardWidth=wide?(innerWidth-12)/3:innerWidth;
        int labelColumn=Math.min(cardWidth/2,metricLabelWidth+12);
        for(int i=0;i<3;i++){
            int cx=x+(wide?i*(cardWidth+6):0),cy=y+(wide?0:i*25);
            g.fill(cx,cy,cx+cardWidth,cy+(wide?55:23),MonitorPaint.PANEL);
            MonitorPaint.text(g,font,metricLabels[i],cx+6,cy+5,MonitorPaint.SUB,wide?cardWidth-12:labelColumn-12);
            MonitorPaint.text(g,font,metricValues[i],cx+(wide?6:labelColumn+6),cy+(wide?20:5),MonitorPaint.TEXT,wide?cardWidth-12:cardWidth-labelColumn-12);
            if(wide)MonitorPaint.text(g,font,metricNotes[i],cx+6,cy+31,MonitorPaint.SUB,cardWidth-12);
            long used=s==null?0:i==0?s.terrain().bytes():i==1?s.geometry().bytes():s.terrain().nonEmpty();
            long budget=s==null?1:i==0?s.terrain().budget():i==1?s.geometry().budget():s.terrain().nodeLimit();
            if(i!=2||s==null||s.terrain().nodeLimit()>0)
                MonitorPaint.meter(g,cx+6,cy+(wide?43:17),cardWidth-12,used,budget,i==1?MonitorPaint.GPU:MonitorPaint.ACCENT);
        }
        int chartY=y+(wide?69:100),chartHeight=bodyY+bodyHeight-chartY-23;
        if(chartHeight>=50){
            MonitorPaint.text(g,font,chartTitle,x,chartY-1,MonitorPaint.SUB,innerWidth-90);
            g.text(font,cpuLegend,x+innerWidth-75,chartY,MonitorPaint.ACCENT,false);g.text(font,gpuLegend,x+innerWidth-35,chartY,MonitorPaint.GPU,false);
            drawChart(g,x+25,chartY+17,innerWidth-30,chartHeight-17);
        }
    }
    private void drawChart(GuiGraphicsExtractor g,int x,int y,int w,int h) {
        g.horizontalLine(x,x+w,y,MonitorPaint.LINE);g.horizontalLine(x,x+w,y+h,MonitorPaint.LINE);
        g.text(font,percentFull,x-25,y-3,MonitorPaint.SUB,false);g.text(font,percentEmpty,x-19,y+h-5,MonitorPaint.SUB,false);
        g.text(font,timeStart,x,y+h+5,MonitorPaint.SUB,false);g.text(font,timeEnd,x+w-18,y+h+5,MonitorPaint.SUB,false);
        int n=session.size();if(n<2)return;long end=session.time(n-1),start=end-60_000_000_000L;
        int lastX=-1,lastCpu=0,lastGpu=0;long lastTime=Long.MIN_VALUE;
        // Two-Hz history, at most sixty stair segments per line; no tessellation or texture uploads.
        for(int i=Math.max(0,n-120);i<n;i+=2){
            int px=x+(int)Math.clamp((session.time(i)-start)/(double)60_000_000_000L*w,0,w);
            int pc=y+h-(int)(Math.clamp(session.cpu(i),0,1)*h),pg=y+h-(int)(Math.clamp(session.gpu(i),0,1)*h);
            if(lastX>=0&&session.time(i)-lastTime<=2_000_000_000L){g.horizontalLine(lastX,px,lastCpu,MonitorPaint.ACCENT);g.verticalLine(px,Math.min(lastCpu,pc),Math.max(lastCpu,pc),MonitorPaint.ACCENT);
                g.horizontalLine(lastX,px,lastGpu,MonitorPaint.GPU);g.verticalLine(px,Math.min(lastGpu,pg),Math.max(lastGpu,pg),MonitorPaint.GPU);}
            lastX=px;lastCpu=pc;lastGpu=pg;lastTime=session.time(i);
        }
    }
    private void drawDiagnostics(GuiGraphicsExtractor g) {
        int x=left+12;
        if(selectedStage>=0){
            MonitorPaint.text(g,font,selectedLabel,x,bodyY,MonitorPaint.ACCENT,innerWidth);
            int start=detailPage*detailLinesPerPage(),end=Math.min(detailLines.size(),start+detailLinesPerPage()),y=bodyY+17;
            for(int i=start;i<end;i++){g.text(font,detailLines.get(i),x,y,MonitorPaint.TEXT,false);y+=11;}
            MonitorPaint.text(g,font,detailPageLabel,left+panelWidth-81,bodyY+bodyHeight-16,MonitorPaint.SUB,44);
        }else{
            MonitorPaint.text(g,font,scope,x,bodyY,MonitorPaint.SUB,innerWidth);
            MonitorPaint.text(g,font,observationText,x,bodyY+bodyHeight-16,MonitorPaint.SUB,innerWidth-(perDiagnosticPage<ROWS.length?60:0));
        }
    }
    private void drawPregeneration(GuiGraphicsExtractor g){
        int x=left+12;
        if(pregenRows.isEmpty()){MonitorPaint.text(g,font,pregenEmpty,x,bodyY+8,MonitorPaint.SUB,innerWidth);return;}
        for(int i=0;i<pregenRows.size();i++){
            var row=pregenRows.get(i);int y=bodyY+i*pregenRowHeight;
            int tone=switch(row.task().state()){case UNAVAILABLE,FAILED,CANCELLED,WAITING->MonitorPaint.WARN;default->MonitorPaint.ACCENT;};
            g.fill(x,y,x+innerWidth,y+pregenRowHeight-6,MonitorPaint.PANEL);
            MonitorPaint.text(g,font,row.title(),x+6,y+6,MonitorPaint.TEXT,innerWidth-row.stateWidth()-24);
            MonitorPaint.text(g,font,row.state(),x+innerWidth-row.stateWidth()-6,y+6,tone,row.stateWidth());
            if(row.task().state()==dev.farfield.monitor.Pregeneration.State.UNAVAILABLE){
                MonitorPaint.text(g,font,pregenUnavailable,x+6,y+25,MonitorPaint.WARN,innerWidth-12);
            }else{
                MonitorPaint.text(g,font,row.counts(),x+6,y+23,MonitorPaint.ACCENT,innerWidth-12);
                MonitorPaint.meter(g,x+6,y+38,innerWidth-12,row.task().completed(),row.task().total(),MonitorPaint.ACCENT);
                MonitorPaint.text(g,font,row.work(),x+6,y+48,MonitorPaint.SUB,innerWidth-12);
                if(pregenRowHeight>=82)MonitorPaint.text(g,font,row.errors(),x+6,y+63,MonitorPaint.SUB,innerWidth-12);
                if(pregenRowHeight>=97)MonitorPaint.text(g,font,row.area(),x+6,y+78,MonitorPaint.ACCENT,innerWidth-12);
                if(pregenRowHeight>=112)MonitorPaint.text(g,font,row.identity(),x+6,y+93,MonitorPaint.SUB,innerWidth-12);
            }
        }
        if(pregenPrevious!=null&&pregenPrevious.visible)g.text(font,pregenPageLabel,left+panelWidth-62,bodyY+bodyHeight-15,MonitorPaint.SUB,false);
        if(pregeneration.snapshot().truncated())MonitorPaint.text(g,font,pregenTruncated,x+26,bodyY+bodyHeight-15,MonitorPaint.WARN,innerWidth-121);
    }
    private void drawBudget(GuiGraphicsExtractor g) {
        for(var field:fields){
            MonitorPaint.text(g,font,fieldLabels[field.field().ordinal()],field.x(),field.y(),draft.changed(field.field())?MonitorPaint.ACCENT:MonitorPaint.SUB,field.width());
            g.fill(field.x()+19,field.y()+10,field.x()+field.width()-60,field.y()+30,MonitorPaint.INSET);
            MonitorPaint.text(g,font,field.unit(),field.x()+field.width()-33,field.y()+16,MonitorPaint.SUB,33);
        }
        MonitorPaint.text(g,font,draftStatus,left+12,bodyY+bodyHeight-15,draft.valid()?MonitorPaint.SUB:MonitorPaint.WARN,innerWidth-(perBudgetPage<BudgetDraft.Field.values().length?90:0));
        if(perBudgetPage<BudgetDraft.Field.values().length)g.text(font,Integer.toString(budgetPage+1),left+panelWidth-62,bodyY+bodyHeight-14,MonitorPaint.SUB,false);
    }
    private void requestHud() {
        if(draft.dirty()){page=Page.BUDGET;message=MonitorPaint.t("finish_draft");rebuildWidgets();return;}finish(true);
    }
    private void finish(boolean hud) {
        minecraft.gui.setScreen(parent);if(hud)MonitorUi.showHud();
    }
    @Override public void onClose() { if(confirm){confirm=false;rebuildWidgets();}else if(draft.dirty()){confirm=true;rebuildWidgets();}else finish(false); }
    @Override public boolean keyPressed(KeyEvent event) {
        if(MonitorUi.matches(event)){MonitorUi.consume(event);onClose();return true;}return super.keyPressed(event);
    }
    @Override public void removed() { closed=true;session.close();pregeneration.close();pregenRows=List.of();observation.clear();observed=null;detailLines=List.of(); }
    @Override public boolean isPauseScreen() { return parent!=null&&parent.isPauseScreen(); }
}
