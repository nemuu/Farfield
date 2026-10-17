package dev.farfield.client;

import dev.farfield.client.cache.NamespaceGenerations;
import dev.farfield.client.cache.CacheIdentityLabel;
import dev.farfield.client.cache.WorldIdentity;
import dev.farfield.mixin.BiomeManagerAccessor;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.storage.LevelResource;

/** Client-thread identity selection; persistent resets change the namespace, never delete old files. */
final class WorldCachePath {
    private static WeakReference<ClientLevel> identityLevel = new WeakReference<>(null);
    private static WorldIdentity identity;
    private static WeakReference<ClientLevel> remoteLevel = new WeakReference<>(null);
    private static String remoteSource;
    private WorldCachePath() {}

    static Path resolve(Minecraft mc) throws IOException {
        return store(mc).resolve(ResourceCacheIdentity.current());
    }

    static Path reset(Minecraft mc) throws IOException {
        return store(mc).reset(ResourceCacheIdentity.current());
    }

    static void forgetLevel() { identityLevel.clear(); identity = null; remoteLevel.clear(); remoteSource = null; }

    static void remoteSource(ClientLevel level,String source) {
        identityLevel.clear(); identity=null; remoteLevel=new WeakReference<>(level); remoteSource=source;
    }

    private static NamespaceGenerations store(Minecraft mc) throws IOException {
        if (mc.level == null) throw new IOException("Cannot select a cache without a client world");
        if (identityLevel.get() != mc.level || identity == null) {
            String source;
            if (remoteLevel.get()==mc.level && remoteSource!=null) {
                source=remoteSource;
            } else if (mc.getSingleplayerServer() != null) {
                source = WorldIdentity.localSource(mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).toRealPath());
            } else if (mc.getCurrentServer() != null && !mc.getCurrentServer().ip.isBlank()) {
                source = WorldIdentity.serverSource(mc.getCurrentServer().ip);
            } else {
                source = "session:" + UUID.randomUUID();
            }
            long seed = ((BiomeManagerAccessor) mc.level.getBiomeManager()).farfield$biomeZoomSeed();
            identity = new WorldIdentity(source, mc.level.dimension().identifier().toString(), seed,
                    mc.level.getMinY(), mc.level.getHeight());
            identityLevel = new WeakReference<>(mc.level);
        }
        Path root=mc.gameDirectory.toPath().resolve("farfield-cache");
        CacheIdentityLabel.remember(root,identity);
        return new NamespaceGenerations(root, identity);
    }
}
