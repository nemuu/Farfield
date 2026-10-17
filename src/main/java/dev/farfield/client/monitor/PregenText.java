package dev.farfield.client.monitor;

import dev.farfield.monitor.Pregeneration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.network.chat.Component;

/** Text is rebuilt on a progress update, never by walking sources during drawing. */
final class PregenText {
    private PregenText(){}
    static Component provider(Pregeneration.Task task){return Component.literal(task.provider().equals("chunky")?"Chunky":"FarField");}
    static Component state(Pregeneration.Task task){
        if(task.provider().equals("chunky")){
            if(task.state()==Pregeneration.State.CANCELLED)return MonitorPaint.t("pregen.chunky_stopped");
            if(task.state()==Pregeneration.State.PAUSED)return MonitorPaint.t("pregen.chunky_paused");
        }
        return MonitorPaint.t("pregen.state."+task.state().name().toLowerCase(Locale.ROOT));
    }
    static Component counts(Pregeneration.Task task){return MonitorPaint.t(task.provider().equals("chunky")?"pregen.processed":"pregen.counts",MonitorPaint.count(task.completed()),MonitorPaint.count(task.total()),String.format(Locale.ROOT,"%.1f",task.percent()));}
    static Component title(Pregeneration.Task task){return provider(task).copy().append(" · ").append(task.world().isEmpty()?MonitorPaint.t("pregen.all_worlds"):Component.literal(task.world()));}
    static Component summary(PregenMonitor source){
        var rows=source.snapshot().tasks();
        if(rows.isEmpty())return MonitorPaint.t(source.unavailable()?"pregen.unavailable":"pregen.loading");
        var first=rows.stream().filter(t->t.state()==Pregeneration.State.RUNNING||t.state()==Pregeneration.State.PAUSED||t.state()==Pregeneration.State.WAITING).findFirst().orElse(rows.getFirst());
        var line=MonitorPaint.t("pregen.short",provider(first),state(first));
        if(first.total()>0)line=line.copy().append(" · ").append(String.format(Locale.ROOT,"%.1f%%",first.percent()));
        if(rows.size()>1)line=line.copy().append(MonitorPaint.t("pregen.more",rows.size()-1));
        return line;
    }
    static List<Component> hud(PregenMonitor source){
        if(!source.available())return List.of();
        if(source.snapshot().tasks().isEmpty())return List.of(summary(source));
        var result=new ArrayList<Component>();
        for(String name:List.of("farfield","chunky")){
            var tasks=source.snapshot().tasks().stream().filter(t->t.provider().equals(name)).toList();
            if(tasks.isEmpty())continue;
            var task=tasks.stream().filter(t->t.state()==Pregeneration.State.RUNNING||t.state()==Pregeneration.State.PAUSED||t.state()==Pregeneration.State.WAITING).findFirst().orElse(tasks.getFirst());
            var line=MonitorPaint.t("pregen.short",provider(task),state(task));
            if(task.total()>0)line=line.copy().append(" ").append(String.format(Locale.ROOT,"%.1f%%",task.percent()));
            if(tasks.size()>1)line=line.copy().append(MonitorPaint.t("pregen.more",tasks.size()-1));
            result.add(line);
        }
        var supply=source.snapshot().supply();if(supply!=null)result.add(MonitorPaint.t("supply.short",supply.radius(),supplyState(source.snapshot())));
        return List.copyOf(result);
    }
    static Component supplyState(Pregeneration.Snapshot value){
        var s=value.supply();var r=value.reception();
        if(s==null)return MonitorPaint.t("supply.upgrade");
        String state=s.paused()?"paused":r!=null&&r.assembling()>0?"assembling":s.transfers()>0?"receiving":s.sourcePending()>0?"verifying":s.unknownNodes()>0?"unknown":"ready";
        return MonitorPaint.t("supply.state."+state);
    }
    static List<Component> supply(Pregeneration.Snapshot value){
        return supply(value,PregenRates.Value.UNKNOWN);
    }
    static List<Component> supply(Pregeneration.Snapshot value,PregenRates.Value rates){
        var s=value.supply();if(s==null)return List.of(MonitorPaint.t("supply.upgrade"));
        var r=value.reception();var lines=new ArrayList<Component>();
        lines.add(MonitorPaint.t("supply.distance",s.radius()));
        lines.add(supplyState(value));
        lines.add(MonitorPaint.t("supply.identity",s.dimension(),s.nonce().toString().substring(0,8)));
        lines.add(MonitorPaint.t("supply.server",MonitorPaint.count(s.nativeColumns()),MonitorPaint.count(s.coarseNodes())));
        lines.add(MonitorPaint.t("supply.work",s.sourcePending(),s.transfers()));
        lines.add(MonitorPaint.t("supply.bytes",String.format(Locale.ROOT,"%.2f",s.bytes()/1048576.0),r==null?"—":String.format(Locale.ROOT,"%.2f",r.bytes()/1048576.0)));
        if(r!=null){
            if(r.recovery()!=null){var recovery=r.recovery();
                lines.add(MonitorPaint.t("supply.source_limit",recovery.centerRadius()));
                lines.add(MonitorPaint.t("supply.recovery",recovery.demandedColumns(),recovery.missingRawColumns(),recovery.requested(),recovery.repaired()));
                if(recovery.metadataDeferrals()>0)lines.add(MonitorPaint.t("supply.recovery_deferred",recovery.metadataDeferrals()));
            }
            lines.add(MonitorPaint.t("supply.received",MonitorPaint.count(r.nativeReceived()),MonitorPaint.count(r.cacheHits())));
            var a=r.assembly();
            if(a==null)lines.add(MonitorPaint.t("supply.assembly",MonitorPaint.count(r.assembling()),MonitorPaint.count(r.appliedColumns()),MonitorPaint.count(r.coarseApplied())));
            else{
                lines.add(MonitorPaint.t("supply.queue",MonitorPaint.count(r.assembling()),a.active()));
                lines.add(MonitorPaint.t("supply.queue_parts",MonitorPaint.count(a.first()),MonitorPaint.count(a.continuing()),MonitorPaint.count(a.refreshing())));
                lines.add(MonitorPaint.t("supply.committed",MonitorPaint.count(r.appliedColumns()),MonitorPaint.count(a.completedColumns()),MonitorPaint.count(r.coarseApplied())));
                lines.add(MonitorPaint.t("supply.receive_rate",rate(rates.received(),rates.known()),rate(rates.reused(),rates.known())));
                lines.add(MonitorPaint.t("supply.assembly_rate",rate(rates.columns(),rates.known()),rate(rates.sections(),rates.known())));
                lines.add(MonitorPaint.t("supply.queue_help"));
            }
        }
        if(s.unknownProbes()>0)lines.add(MonitorPaint.t("supply.unknown",MonitorPaint.count(s.unknownNodes()),MonitorPaint.count(s.unknownProbes())));
        var task=value.manual();if(task!=null){lines.add(MonitorPaint.t("pregen.area",task.x(),task.z(),task.radius()));lines.add(MonitorPaint.t("pregen.identity",task.id().toString().substring(0,8),MonitorPaint.t("pregen.wait."+task.waiting().name().toLowerCase(Locale.ROOT))));}
        lines.add(MonitorPaint.t("supply.scope"));lines.add(MonitorPaint.t("supply.far_scope"));return List.copyOf(lines);
    }
    private static String rate(double value,boolean known){return known?String.format(Locale.ROOT,"%.1f",value):"—";}
}
