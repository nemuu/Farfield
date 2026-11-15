package dev.farfield.server.protocol;

import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Protocol 1 is optional and negotiated before any automatic terrain work. */
public final class Packets {
    private Packets(){}
    private static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> type(String name){return new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("farfield_server",name));}
    /** Estimates have an explicit offer type; they can never be mistaken for saved terrain. */
    public record PreviewOffer(CoarseOffer offer)implements CustomPacketPayload{
        public static final Type<PreviewOffer> TYPE=Packets.type("preview_offer_v1");
        public static final StreamCodec<FriendlyByteBuf,PreviewOffer> CODEC=StreamCodec.ofMember((p,b)->CoarseOffer.CODEC.encode(b,p.offer),b->new PreviewOffer(CoarseOffer.CODEC.decode(b)));
        public Type<PreviewOffer> type(){return TYPE;}
    }
    public record PreviewInfo(UUID nonce,int state)implements CustomPacketPayload{
        public PreviewInfo{if(state<0||state>3)throw new IllegalArgumentException("Invalid preview state");}
        public static final Type<PreviewInfo> TYPE=Packets.type("preview_info_v1");
        public static final StreamCodec<FriendlyByteBuf,PreviewInfo> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeByte(p.state);},b->new PreviewInfo(b.readUUID(),b.readUnsignedByte()));
        public Type<PreviewInfo> type(){return TYPE;}
    }
    public record ViewDemand(UUID nonce,dev.farfield.server.SourceDemand demand)implements CustomPacketPayload{
        public static final Type<ViewDemand> TYPE=Packets.type("view_demand_v1");
        public static final StreamCodec<FriendlyByteBuf,ViewDemand> CODEC=StreamCodec.ofMember((p,b)->{
            var d=p.demand;b.writeUUID(p.nonce);b.writeVarInt(d.visibleRadius());b.writeFloat(d.focalPixels());b.writeFloat(d.aspect());b.writeVarInt(d.viewportHeight());b.writeVarInt(d.lodPixels());b.writeFloat(d.yaw());b.writeBoolean(d.preview());
        },b->new ViewDemand(b.readUUID(),new dev.farfield.server.SourceDemand(b.readVarInt(),b.readFloat(),b.readFloat(),b.readVarInt(),b.readVarInt(),b.readFloat(),b.readBoolean())));
        public Type<ViewDemand> type(){return TYPE;}
    }
    /** Missing native neighbors of a visible detail group, within the existing raw-source radius. */
    public record DetailSources(UUID nonce,long[] columns)implements CustomPacketPayload{
        public DetailSources{java.util.Objects.requireNonNull(nonce);if(columns.length>64)throw new IllegalArgumentException("Too many detail sources");columns=columns.clone();}
        @Override public long[] columns(){return columns.clone();}
        public static final Type<DetailSources> TYPE=Packets.type("detail_sources_v1");
        public static final StreamCodec<FriendlyByteBuf,DetailSources> CODEC=StreamCodec.ofMember((p,b)->{
            b.writeUUID(p.nonce);b.writeVarInt(p.columns.length);for(long key:p.columns)b.writeLong(key);
        },b->{var nonce=b.readUUID();int count=b.readVarInt();if(count<0||count>64)throw new IllegalArgumentException("Invalid detail source count");
            long[] keys=new long[count];for(int i=0;i<count;i++)keys[i]=b.readLong();return new DetailSources(nonce,keys);});
        public Type<DetailSources> type(){return TYPE;}
    }
    public record HelloV2(int radius)implements CustomPacketPayload{
        public static final Type<HelloV2> TYPE=Packets.type("hello_v2");
        public static final StreamCodec<FriendlyByteBuf,HelloV2> CODEC=StreamCodec.ofMember((p,b)->b.writeVarInt(p.radius),b->new HelloV2(b.readVarInt()));
        public HelloV2{if(radius<0||radius>2048||radius==1)throw new IllegalArgumentException("Invalid radius");}
        public Type<HelloV2> type(){return TYPE;}
    }
    public record WorldV2(World world,int slots,int bytes)implements CustomPacketPayload{
        public static final Type<WorldV2> TYPE=Packets.type("world_v2");
        public static final StreamCodec<FriendlyByteBuf,WorldV2> CODEC=StreamCodec.ofMember((p,b)->{World.CODEC.encode(b,p.world);b.writeVarInt(p.slots);b.writeVarInt(p.bytes);},b->new WorldV2(World.CODEC.decode(b),b.readVarInt(),b.readVarInt()));
        public WorldV2{if(slots<1||slots>TransferBudget.MAX_SLOTS||bytes<ColumnCodec.MAX_BYTES||bytes>TransferBudget.PLAYER_BYTES)throw new IllegalArgumentException("Invalid window");}
        public Type<WorldV2> type(){return TYPE;}
    }
    public record Retire(UUID nonce,long transfer,boolean coarse)implements CustomPacketPayload{
        public static final Type<Retire> TYPE=Packets.type("retire_v2");
        public static final StreamCodec<FriendlyByteBuf,Retire> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeLong(p.transfer);b.writeBoolean(p.coarse);},b->new Retire(b.readUUID(),b.readLong(),b.readBoolean()));
        public Retire{if(transfer<1)throw new IllegalArgumentException("Invalid transfer");}
        public Type<Retire> type(){return TYPE;}
    }
    /** Coordinate presence is a scheduling hint, never a terrain validation or durable receipt. */
    public record CacheHints(UUID nonce,int x,int z,boolean first,boolean done,long[] columns)implements CustomPacketPayload{
        public static final Type<CacheHints> TYPE=Packets.type("cache_hints_v2");
        public CacheHints{if(columns.length>256||Math.abs((long)x)>1_875_000||Math.abs((long)z)>1_875_000)throw new IllegalArgumentException("Invalid hints");columns=columns.clone();}
        public static final StreamCodec<FriendlyByteBuf,CacheHints> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeInt(p.x);b.writeInt(p.z);b.writeBoolean(p.first);b.writeBoolean(p.done);b.writeVarInt(p.columns.length);for(long column:p.columns)b.writeLong(column);},b->{var nonce=b.readUUID();int x=b.readInt(),z=b.readInt();boolean first=b.readBoolean(),done=b.readBoolean();int count=b.readVarInt();if(count<0||count>256)throw new IllegalArgumentException("Invalid hint count");long[] columns=new long[count];for(int i=0;i<count;i++)columns[i]=b.readLong();return new CacheHints(nonce,x,z,first,done,columns);});
        public Type<CacheHints> type(){return TYPE;}
    }
    public record PregenQuery(long token) implements CustomPacketPayload {
        public static final Type<PregenQuery> TYPE=Packets.type("pregen_query_v1");
        public static final StreamCodec<FriendlyByteBuf,PregenQuery> CODEC=StreamCodec.ofMember((p,b)->b.writeLong(p.token),b->new PregenQuery(b.readLong()));
        public Type<PregenQuery> type(){return TYPE;}
    }
    public record PregenQueryV2(long token)implements CustomPacketPayload{
        public static final Type<PregenQueryV2> TYPE=Packets.type("pregen_query_v2");
        public static final StreamCodec<FriendlyByteBuf,PregenQueryV2> CODEC=StreamCodec.ofMember((p,b)->b.writeLong(p.token),b->new PregenQueryV2(b.readLong()));
        public Type<PregenQueryV2> type(){return TYPE;}
    }
    public record PregenReportV2(long token,dev.farfield.monitor.Pregeneration.Snapshot snapshot)implements CustomPacketPayload{
        public static final Type<PregenReportV2> TYPE=Packets.type("pregen_report_v2");
        public static final StreamCodec<FriendlyByteBuf,PregenReportV2> CODEC=StreamCodec.ofMember((p,b)->{
            PregenReport.CODEC.encode(b,new PregenReport(p.token,p.snapshot));
            var task=p.snapshot.manual();b.writeBoolean(task!=null);if(task!=null){b.writeUUID(task.id());b.writeInt(task.x());b.writeInt(task.z());b.writeVarInt(task.radius());b.writeByte(task.waiting().ordinal());}
            var s=p.snapshot.supply();b.writeBoolean(s!=null);if(s!=null){b.writeUUID(s.nonce());b.writeUtf(s.dimension(),128);b.writeVarInt(s.radius());b.writeVarInt(s.nativeColumns());b.writeVarInt(s.coarseNodes());b.writeVarInt(s.sourcePending());b.writeVarInt(s.transfers());b.writeVarLong(s.bytes());b.writeVarLong(s.unknownProbes());b.writeVarInt(s.unknownNodes());b.writeBoolean(s.paused());}
        },b->{
            var base=PregenReport.CODEC.decode(b);dev.farfield.monitor.Pregeneration.Manual task=null;
            if(b.readBoolean()){
                var id=b.readUUID();int x=b.readInt(),z=b.readInt(),radius=b.readVarInt(),code=b.readUnsignedByte();
                var values=dev.farfield.monitor.Pregeneration.Wait.values();if(code>=values.length)throw new IllegalArgumentException("Invalid task wait reason");
                task=new dev.farfield.monitor.Pregeneration.Manual(id,x,z,radius,values[code]);
            }
            dev.farfield.monitor.Pregeneration.Supply s=null;
            if(b.readBoolean())s=new dev.farfield.monitor.Pregeneration.Supply(b.readUUID(),b.readUtf(128),b.readVarInt(),b.readVarInt(),b.readVarInt(),b.readVarInt(),b.readVarInt(),b.readVarLong(),b.readVarLong(),b.readVarInt(),b.readBoolean());
            return new PregenReportV2(base.token(),new dev.farfield.monitor.Pregeneration.Snapshot(base.snapshot().tasks(),base.snapshot().truncated(),task,s,null));
        });
        public Type<PregenReportV2> type(){return TYPE;}
    }
    public record PregenReport(long token,dev.farfield.monitor.Pregeneration.Snapshot snapshot) implements CustomPacketPayload {
        public static final Type<PregenReport> TYPE=Packets.type("pregen_report_v1");
        public static final StreamCodec<FriendlyByteBuf,PregenReport> CODEC=StreamCodec.ofMember((p,b)->{
            b.writeLong(p.token);b.writeBoolean(p.snapshot.truncated());b.writeVarInt(p.snapshot.tasks().size());
            for(var task:p.snapshot.tasks()){
                b.writeUtf(task.provider(),16);b.writeUtf(task.world(),128);b.writeByte(task.state().ordinal());
                b.writeVarLong(task.completed());b.writeVarLong(task.total());b.writeVarLong(task.failed());b.writeVarLong(task.cancelled());b.writeVarInt(task.inFlight());
            }
        },b->{
            long token=b.readLong();boolean truncated=b.readBoolean();int count=b.readVarInt();
            if(count<0||count>dev.farfield.monitor.Pregeneration.MAX_TASKS)throw new IllegalArgumentException("Invalid task count");
            var tasks=new java.util.ArrayList<dev.farfield.monitor.Pregeneration.Task>(count);
            for(int i=0;i<count;i++){
                String provider=b.readUtf(16),world=b.readUtf(128);int code=b.readUnsignedByte();
                var states=dev.farfield.monitor.Pregeneration.State.values();
                if(code>=states.length)throw new IllegalArgumentException("Invalid task state");
                tasks.add(new dev.farfield.monitor.Pregeneration.Task(provider,world,states[code],b.readVarLong(),b.readVarLong(),b.readVarLong(),b.readVarLong(),b.readVarInt()));
            }
            return new PregenReport(token,new dev.farfield.monitor.Pregeneration.Snapshot(tasks,truncated));
        });
        public Type<PregenReport> type(){return TYPE;}
    }
    public record CoarseOffer(UUID nonce,long transfer,int level,int x,int z,long revision,String hash,int rawBytes,int wireBytes) implements CustomPacketPayload {
        public static final Type<CoarseOffer> TYPE=Packets.type("coarse_offer_v1");
        public static final StreamCodec<FriendlyByteBuf,CoarseOffer> CODEC=StreamCodec.ofMember((p,b)->{
            b.writeUUID(p.nonce);b.writeLong(p.transfer);b.writeVarInt(p.level);b.writeInt(p.x);b.writeInt(p.z);b.writeLong(p.revision);
            b.writeUtf(p.hash,64);b.writeVarInt(p.rawBytes);b.writeVarInt(p.wireBytes);
        },b->new CoarseOffer(b.readUUID(),b.readLong(),b.readVarInt(),b.readInt(),b.readInt(),b.readLong(),b.readUtf(64),b.readVarInt(),b.readVarInt()));
        public CoarseOffer {
            new dev.farfield.server.CoarseOrder.Key(level,x,z);
            if(transfer<1||revision<1||revision>VersionedColumn.MAX_REVISION||!hash.matches("[0-9a-f]{64}")||rawBytes<1||rawBytes>ColumnCodec.MAX_BYTES||wireBytes<1||wireBytes>2*1024*1024)throw new IllegalArgumentException("Invalid coarse offer");
        }
        public Type<CoarseOffer> type(){return TYPE;}
    }
    public record CoarseFragment(UUID nonce,long transfer,int offset,byte[] bytes) implements CustomPacketPayload {
        public static final Type<CoarseFragment> TYPE=Packets.type("coarse_fragment_v1");
        public static final StreamCodec<FriendlyByteBuf,CoarseFragment> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeLong(p.transfer);b.writeVarInt(p.offset);b.writeByteArray(p.bytes);},b->new CoarseFragment(b.readUUID(),b.readLong(),b.readVarInt(),b.readByteArray(ColumnCodec.FRAGMENT_BYTES)));
        public CoarseFragment{if(offset<0||offset>2*1024*1024||bytes.length<1||bytes.length>ColumnCodec.FRAGMENT_BYTES)throw new IllegalArgumentException("Invalid coarse fragment");}
        public Type<CoarseFragment> type(){return TYPE;}
    }
    /** APPLIED=1 acknowledges resource-specific import; cache persistence alone does not release backpressure. */
    public record CoarseReceipt(UUID nonce,long transfer,int result) implements CustomPacketPayload {
        public static final Type<CoarseReceipt> TYPE=Packets.type("coarse_receipt_v1");
        public static final StreamCodec<FriendlyByteBuf,CoarseReceipt> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeLong(p.transfer);b.writeByte(p.result);},b->new CoarseReceipt(b.readUUID(),b.readLong(),b.readUnsignedByte()));
        public CoarseReceipt{if(result<0||result>2)throw new IllegalArgumentException("Invalid coarse receipt");}
        public Type<CoarseReceipt> type(){return TYPE;}
    }
    public record CoarseUnknown(UUID nonce,int level,int x,int z,int knownChildren) implements CustomPacketPayload {
        public static final Type<CoarseUnknown> TYPE=Packets.type("coarse_unknown_v1");
        public static final StreamCodec<FriendlyByteBuf,CoarseUnknown> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeVarInt(p.level);b.writeInt(p.x);b.writeInt(p.z);b.writeByte(p.knownChildren);},b->new CoarseUnknown(b.readUUID(),b.readVarInt(),b.readInt(),b.readInt(),b.readUnsignedByte()));
        public CoarseUnknown{new dev.farfield.server.CoarseOrder.Key(level,x,z);if(knownChildren<0||knownChildren>15)throw new IllegalArgumentException("Invalid known mask");}
        public Type<CoarseUnknown> type(){return TYPE;}
    }
    public record Hello(int radius) implements CustomPacketPayload {
        public static final Type<Hello> TYPE=Packets.type("hello");
        public static final StreamCodec<FriendlyByteBuf,Hello> CODEC=StreamCodec.ofMember((p,b)->b.writeVarInt(p.radius),b->new Hello(b.readVarInt()));
        public Type<Hello> type(){return TYPE;}
    }
    public record World(UUID nonce,UUID server,UUID world,long epoch,String dimension,long zoomSeed,int minY,int height,boolean sky,int radius) implements CustomPacketPayload {
        public static final Type<World> TYPE=Packets.type("world");
        public static final StreamCodec<FriendlyByteBuf,World> CODEC=StreamCodec.ofMember((p,b)->{
            b.writeUUID(p.nonce);b.writeUUID(p.server);b.writeUUID(p.world);b.writeLong(p.epoch);b.writeUtf(p.dimension,256);b.writeLong(p.zoomSeed);
            b.writeInt(p.minY);b.writeInt(p.height);b.writeBoolean(p.sky);b.writeVarInt(p.radius);
        },b->new World(b.readUUID(),b.readUUID(),b.readUUID(),b.readLong(),b.readUtf(256),b.readLong(),b.readInt(),b.readInt(),b.readBoolean(),b.readVarInt()));
        public Type<World> type(){return TYPE;}
    }
    public record Offer(UUID nonce,long transfer,int x,int z,long revision,String hash,int rawBytes,int wireBytes) implements CustomPacketPayload {
        public static final Type<Offer> TYPE=Packets.type("offer");
        public static final StreamCodec<FriendlyByteBuf,Offer> CODEC=StreamCodec.ofMember((p,b)->{
            b.writeUUID(p.nonce);b.writeLong(p.transfer);b.writeInt(p.x);b.writeInt(p.z);b.writeLong(p.revision);b.writeUtf(p.hash,64);b.writeVarInt(p.rawBytes);b.writeVarInt(p.wireBytes);
        },b->new Offer(b.readUUID(),b.readLong(),b.readInt(),b.readInt(),b.readLong(),b.readUtf(64),b.readVarInt(),b.readVarInt()));
        public Offer { if(transfer<1||revision<1||revision>VersionedColumn.MAX_REVISION||Math.abs((long)x)>1_875_000||Math.abs((long)z)>1_875_000
                ||!hash.matches("[0-9a-f]{64}")||rawBytes<1||rawBytes>ColumnCodec.MAX_BYTES||wireBytes<1||wireBytes>ColumnCodec.MAX_BYTES)throw new IllegalArgumentException("Invalid offer"); }
        public Type<Offer> type(){return TYPE;}
    }
    /** NEED=0, HAVE=1 (durable native cache), RETRY=2. Receipts address one negotiated transfer. */
    /** The client finished the work for every column it accepted so far ({@code accepted} of them). */
    public record ViewReady(UUID nonce,long accepted) implements CustomPacketPayload {
        public static final Type<ViewReady> TYPE=Packets.type("view_ready_v1");
        public static final StreamCodec<FriendlyByteBuf,ViewReady> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeVarLong(p.accepted);},b->new ViewReady(b.readUUID(),b.readVarLong()));
        public ViewReady { if(accepted<0)throw new IllegalArgumentException("Invalid view readiness"); }
        public Type<ViewReady> type(){return TYPE;}
    }
    public record Receipt(UUID nonce,long transfer,int result) implements CustomPacketPayload {
        public static final Type<Receipt> TYPE=Packets.type("receipt");
        public static final StreamCodec<FriendlyByteBuf,Receipt> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeLong(p.transfer);b.writeByte(p.result);},b->new Receipt(b.readUUID(),b.readLong(),b.readUnsignedByte()));
        public Receipt { if(result<0||result>2)throw new IllegalArgumentException("Invalid receipt"); }
        public Type<Receipt> type(){return TYPE;}
    }
    public record Fragment(UUID nonce,long transfer,int offset,byte[] bytes) implements CustomPacketPayload {
        public static final Type<Fragment> TYPE=Packets.type("fragment");
        public static final StreamCodec<FriendlyByteBuf,Fragment> CODEC=StreamCodec.ofMember((p,b)->{b.writeUUID(p.nonce);b.writeLong(p.transfer);b.writeVarInt(p.offset);b.writeByteArray(p.bytes);},b->new Fragment(b.readUUID(),b.readLong(),b.readVarInt(),b.readByteArray(ColumnCodec.FRAGMENT_BYTES)));
        public Fragment { if(offset<0||offset>ColumnCodec.MAX_BYTES||bytes.length<1||bytes.length>ColumnCodec.FRAGMENT_BYTES)throw new IllegalArgumentException("Invalid fragment"); }
        public Type<Fragment> type(){return TYPE;}
    }
}
