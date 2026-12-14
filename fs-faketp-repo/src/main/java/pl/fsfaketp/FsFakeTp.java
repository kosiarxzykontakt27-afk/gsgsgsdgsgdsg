package pl.fsfaketp;

import com.mojang.authlib.GameProfile;
import com.mojang.datafixers.util.Pair;
import java.util.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.data.DataTracker;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.World;
import java.lang.reflect.Constructor;

public class FsFakeTp implements ModInitializer {

    // target musi miec wspolrzedne X i Z w zakresie od -MAX_RANGE do MAX_RANGE
    private static final double MAX_RANGE = 1000;

    private static final EquipmentSlot[] SLOTS = {
        EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
        EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private static class Session {
        RegistryKey<World> worldKey;
        double x, y, z;
        float yaw, pitch;
        GameMode prevMode;
        ServerPlayerEntity fake;
        UUID targetId;
        boolean sneakLast;
        List<Pair<EquipmentSlot, ItemStack>> equipment = new ArrayList<>();
        final Set<UUID> viewers = new HashSet<>();
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(
                CommandManager.literal("fs-tp")
                    .requires(src -> src.hasPermissionLevel(2))
                    .executes(ctx -> {
                        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
                        if (!SESSIONS.containsKey(p.getUuid())) {
                            ctx.getSource().sendError(Text.literal("Nie jestes w fake-spectatorze. Uzyj /fs-tp <nick>"));
                            return 0;
                        }
                        stop(ctx.getSource().getServer(), p.getUuid());
                        return 1;
                    })
                    .then(CommandManager.argument("target", EntityArgumentType.player())
                        .executes(ctx -> {
                            ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
                            ServerPlayerEntity t = EntityArgumentType.getPlayer(ctx, "target");
                            return start(ctx.getSource(), p, t);
                        })
                    )
            )
        );

        ServerTickEvents.END_SERVER_TICK.register(this::tick);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
            stop(server, handler.player.getUuid()));

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (UUID id : new ArrayList<>(SESSIONS.keySet())) stop(server, id);
        });
    }

    private static int start(ServerCommandSource src, ServerPlayerEntity p, ServerPlayerEntity t) {
        if (p == t) {
            src.sendError(Text.literal("Nie mozesz zrobic fs-tp do siebie."));
            return 0;
        }
        if (t.getServerWorld().getRegistryKey() != p.getServerWorld().getRegistryKey()
                && !SESSIONS.containsKey(p.getUuid())) {
            src.sendError(Text.literal("Ten gracz jest w innym wymiarze."));
            return 0;
        }
        if (Math.abs(t.getX()) > MAX_RANGE || Math.abs(t.getZ()) > MAX_RANGE) {
            src.sendError(Text.literal("Ten gracz jest poza obszarem (max "
                + (int) MAX_RANGE + " na " + (int) MAX_RANGE + ")."));
            return 0;
        }

        Session s = SESSIONS.get(p.getUuid());
        if (s == null) {
            s = new Session();
            s.worldKey = p.getServerWorld().getRegistryKey();
            s.x = p.getX();
            s.y = p.getY();
            s.z = p.getZ();
            s.yaw = p.getYaw();
            s.pitch = p.getPitch();
            s.prevMode = p.interactionManager.getGameMode();
            for (EquipmentSlot slot : SLOTS) {
                ItemStack st = p.getEquippedStack(slot);
                if (!st.isEmpty()) s.equipment.add(Pair.of(slot, st.copy()));
            }

            GameProfile rp = p.getGameProfile();
            GameProfile fp = new GameProfile(UUID.randomUUID(), rp.getName());
            fp.getProperties().putAll(rp.getProperties());
            ServerPlayerEntity fake = new ServerPlayerEntity(
                p.getServer(), p.getServerWorld(), fp, p.getClientOptions());
            fake.refreshPositionAndAngles(s.x, s.y, s.z, s.yaw, s.pitch);
            fake.setHeadYaw(s.yaw);
            s.fake = fake;

            SESSIONS.put(p.getUuid(), s);
            p.changeGameMode(GameMode.SPECTATOR);
            refreshViewers(p.getServer(), p, s);
        }
        s.targetId = t.getUuid();
        s.sneakLast = false;
        p.setCameraEntity(t);

        final String name = t.getName().getString();
        src.sendFeedback(() -> Text.literal("§aFake-spectator: §e" + name
            + " §7(lewy Shift lub /fs-tp = powrot)"), false);
        return 1;
    }

    private void tick(MinecraftServer server) {
        if (SESSIONS.isEmpty()) return;
        List<UUID> toStop = new ArrayList<>();
        for (Map.Entry<UUID, Session> e : SESSIONS.entrySet()) {
            Session s = e.getValue();
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(e.getKey());
            if (p == null || p.isRemoved()) {
                toStop.add(e.getKey());
                continue;
            }

            ServerPlayerEntity t = server.getPlayerManager().getPlayer(s.targetId);
            if (t == null) {
                p.sendMessage(Text.literal("§7Gracz wyszedl z serwera."), false);
                toStop.add(e.getKey());
                continue;
            }

            boolean sneak = p.isSneaking();
            if (p.getCameraEntity() != t) {
                if (sneak || s.sneakLast) {
                    toStop.add(e.getKey());
                    continue;
                }
                if (t.isAlive() && !t.isRemoved()) {
                    p.setCameraEntity(t);
                }
            }
            s.sneakLast = sneak;

            refreshViewers(server, p, s);
        }
        for (UUID id : toStop) stop(server, id);
    }

    private static void refreshViewers(MinecraftServer server, ServerPlayerEntity owner, Session s) {
        s.viewers.removeIf(id -> server.getPlayerManager().getPlayer(id) == null);
        for (ServerPlayerEntity v : server.getPlayerManager().getPlayerList()) {
            if (v == owner) continue;
            boolean sameWorld = v.getServerWorld().getRegistryKey() == s.worldKey;
            double d = sameWorld ? v.squaredDistanceTo(s.x, s.y, s.z) : Double.MAX_VALUE;
            boolean has = s.viewers.contains(v.getUuid());
            if (!has && d < 70 * 70) {
                show(s, v);
                s.viewers.add(v.getUuid());
            } else if (has && d > 100 * 100) {
                hide(s, v);
                s.viewers.remove(v.getUuid());
            }
        }
    }

    private static void show(Session s, ServerPlayerEntity viewer) {
        ServerPlayNetworkHandler h = viewer.networkHandler;
        ServerPlayerEntity f = s.fake;

        h.sendPacket(buildAddPacket(f));

        h.sendPacket(new EntitySpawnS2CPacket(
            f.getId(), f.getUuid(), s.x, s.y, s.z, s.pitch, s.yaw,
            EntityType.PLAYER, 0, Vec3d.ZERO, s.yaw));

        List<DataTracker.SerializedEntry<?>> entries = f.getDataTracker().getChangedEntries();
        if (entries != null && !entries.isEmpty()) {
            h.sendPacket(new EntityTrackerUpdateS2CPacket(f.getId(), entries));
        }

        h.sendPacket(new EntitySetHeadYawS2CPacket(f, (byte) MathHelper.floor(s.yaw * 256.0f / 360.0f)));

        if (!s.equipment.isEmpty()) {
            h.sendPacket(new EntityEquipmentUpdateS2CPacket(f.getId(), s.equipment));
        }
    }

    // buduje pakiet ADD_PLAYER przez refleksje, zeby nie zalezec od dokladnej liczby argumentow konstruktorow
    private static PlayerListS2CPacket buildAddPacket(ServerPlayerEntity f) {
        try {
            Constructor<?> ec = null;
            for (Constructor<?> c : PlayerListS2CPacket.Entry.class.getDeclaredConstructors()) {
                if (c.getParameterCount() > 0 && c.getParameterTypes()[0] == UUID.class
                        && (ec == null || c.getParameterCount() > ec.getParameterCount())) {
                    ec = c;
                }
            }
            ec.setAccessible(true);
            Class<?>[] types = ec.getParameterTypes();
            Object[] args = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                Class<?> t = types[i];
                if (t == UUID.class) args[i] = f.getUuid();
                else if (t == GameProfile.class) args[i] = f.getGameProfile();
                else if (t == boolean.class) args[i] = false;
                else if (t == int.class) args[i] = 0;
                else if (t == GameMode.class) args[i] = GameMode.SURVIVAL;
                else args[i] = null;
            }
            Object entry = ec.newInstance(args);

            Constructor<?> pc = null;
            for (Constructor<?> c : PlayerListS2CPacket.class.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 2 && pt[0] == EnumSet.class && pt[1] == List.class) pc = c;
            }
            pc.setAccessible(true);
            return (PlayerListS2CPacket) pc.newInstance(
                EnumSet.of(PlayerListS2CPacket.Action.ADD_PLAYER), List.of(entry));
        } catch (Exception e) {
            throw new RuntimeException("fs-faketp: nie mozna zbudowac pakietu gracza", e);
        }
    }

    private static void hide(Session s, ServerPlayerEntity viewer) {
        ServerPlayNetworkHandler h = viewer.networkHandler;
        h.sendPacket(new EntitiesDestroyS2CPacket(s.fake.getId()));
        h.sendPacket(new PlayerRemoveS2CPacket(List.of(s.fake.getUuid())));
    }

    private static void stop(MinecraftServer server, UUID id) {
        Session s = SESSIONS.remove(id);
        if (s == null) return;

        for (UUID vid : s.viewers) {
            ServerPlayerEntity v = server.getPlayerManager().getPlayer(vid);
            if (v != null) hide(s, v);
        }

        ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
        if (p == null) return;

        p.setCameraEntity(p);
        ServerWorld w = server.getWorld(s.worldKey);
        if (w != null) {
            p.teleport(w, s.x, s.y, s.z, Set.of(), s.yaw, s.pitch, false);
        }
        p.changeGameMode(s.prevMode);
        p.fallDistance = 0;
        p.sendMessage(Text.literal("§7Wrociles z fake-spectatora."), false);
    }
}
