package dev.scyphoz.dappermap.dynamic;

import com.google.gson.*;
import com.hypixel.hytale.builtin.adventure.memories.MemoriesPlugin;
import com.hypixel.hytale.builtin.adventure.memories.memories.Memory;
import com.hypixel.hytale.builtin.adventure.memories.memories.npc.NPCMemory;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.ComponentAccessor;
import com.hypixel.hytale.component.ComponentRegistryProxy;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.SystemGroup;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.spatial.SpatialResource;
import com.hypixel.hytale.component.spatial.SpatialStructure;
import com.hypixel.hytale.component.system.tick.TickingSystem;
import com.hypixel.hytale.protocol.GameMode;
import com.hypixel.hytale.server.core.asset.type.attitude.Attitude;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.HiddenPlayersManager;
import com.hypixel.hytale.server.core.modules.entity.EntityModule;
import com.hypixel.hytale.server.core.modules.entity.component.HiddenFromAdventurePlayers;
import com.hypixel.hytale.server.core.modules.entity.component.Spectating;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.Damage;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageEventSystem;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageModule;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathSystems;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerSettings;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.asset.builder.BuilderInfo;
import com.hypixel.hytale.server.npc.asset.builder.BuilderManager;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.corecomponents.combat.ActionAttack;
import com.hypixel.hytale.server.npc.corecomponents.combat.BodyMotionCharge;
import com.hypixel.hytale.server.npc.corecomponents.movement.BodyMotionFind;
import com.hypixel.hytale.server.npc.corecomponents.movement.BodyMotionMaintainDistance;
import com.hypixel.hytale.server.npc.corecomponents.movement.BodyMotionMoveAway;
import com.hypixel.hytale.server.npc.instructions.Action;
import com.hypixel.hytale.server.npc.instructions.ActionList;
import com.hypixel.hytale.server.npc.instructions.BodyMotion;
import com.hypixel.hytale.server.npc.instructions.Instruction;
import com.hypixel.hytale.server.npc.movement.Steering;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.CombatSupport;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import com.hypixel.hytale.server.npc.role.support.WorldSupport;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponentCollection;
import dev.scyphoz.dappermap.integration.NativeWorldMapIntegration;
import dev.scyphoz.dappermap.util.DapperMapUtil;
import org.joml.Vector3d;
import org.joml.Vector3dc;

import java.awt.Color;
import java.io.IOException;
import java.io.Reader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static dev.scyphoz.dappermap.dynamic.DynamicMinimapColours.Key.*;
import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonAny;
import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonDisabled;
import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonObject;
import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonString;


/** Converts nearby NPC and player entities into coloured minimap markers (or creature icons). */
public final class DynamicEntityScanner {

    private DynamicEntityScanner() {
    }

    /**
     * @param threats per-viewer colour cache (may be null to classify every creature afresh).
     * @param icons   per-viewer creature icon keys, used when Creature Markers is set to Icons.
     * @param playerIcons per-viewer player head icon keys, used when Player Markers is set to Icons.
     * @param memories per-viewer uncollected-memory check, or null when Uncollected Memories is off.
     * @param fallback per-viewer results of the slow scan used while Hytale's spatial index is unavailable.
     */
    public static List<DynamicMinimapMarker> scan(Store<EntityStore> store, Ref<EntityStore> playerRef, Vector3d playerPosition,
                                                  double radius, DynamicMinimapSetting settings, ThreatCache threats,
                                                  DynamicCreatureIcons.KeyCache icons,
                                                  DynamicCreatureIcons.PlayerKeyCache playerIcons,
                                                  PendingMemories memories, FallbackScans fallback) {
        ArrayList<DynamicMinimapMarker> markers = new ArrayList<>();
        double radiusSq = radius * radius;
        double playerX = playerPosition.x();
        double playerY = playerPosition.y();
        double playerZ = playerPosition.z();
        // Hostile-only keeps a larger nearest-first pool so passive creatures nearby cannot
        // use up the marker limit before more distant hostiles are reached.
        boolean hostileOnly = settings.hostileCreaturesOnly;
        NearestNpcs creatures = settings.showEntities
                ? new NearestNpcs(settings.creatureMarkerLimit, hostileOnly, playerX, playerZ) : null;
        double verticalRange = settings.limitMobHeight ? settings.mobVerticalRange : 0.0D;
        // Critter Markers: passive (flee-only) ground and/or flying critters to leave out (bits, 0 = none).
        int hiddenCritters = settings.critterFilter;
        // Creatures Hytale hides from this viewer (HiddenFromAdventurePlayers) stay off the minimap too.
        boolean viewerHidesMarked = settings.showEntities && hidesMarkedEntities(store, playerRef);
        if (settings.showEntities) {
            // Exact radius and height checks on current positions; only the nearest few are kept.
            for (Ref<EntityStore> npcRef : nearbyOrScan(store, playerPosition, radius, verticalRange, true, fallback)) {
                try {
                    if (!npcRef.isValid()) continue;
                    TransformComponent transform = store.getComponent(npcRef, TransformComponent.getComponentType());
                    if (transform == null) continue;
                    Vector3d position = transform.getPosition();
                    double dx = position.x() - playerX, dz = position.z() - playerZ;
                    if (dx * dx + dz * dz > radiusSq || (verticalRange > 0 && Math.abs(position.y() - playerY) > verticalRange)
                            || !creatures.wouldAccept(position.x(), position.z())) continue;
                    // 0.8.0-pre.6: role data lives on NPCComponent (NPCEntity is now an empty shell).
                    NPCComponent npc = store.getComponent(npcRef, NPCComponent.getComponentType());
                    if (npc == null) continue;
                    // One archetype read: a dying creature keeps NPCComponent (and its last target)
                    // until its corpse is removed after the death animation, and hidden creatures
                    // are not sent to this viewer at all; neither gets a marker or a marker slot.
                    var archetype = store.getArchetype(npcRef);
                    if (archetype.contains(DeathComponent.getComponentType())
                            || viewerHidesMarked && archetype.contains(
                            HiddenFromAdventurePlayers.getComponentType())) continue;
                    // Hidden critters are dropped before the nearest-first limit (they never use a
                    // marker slot) and need no threat check: flee-only creatures can't attack.
                    // One cached per-role lookup; a role still loading shows until it is known.
                    if (hiddenCritters != 0 && (profileOf(npc).critter() & hiddenCritters) != 0) continue;
                    creatures.add(npcRef, npc, position.x(), position.z(), position.y() - playerY);
                } catch (RuntimeException | LinkageError ignored) { } // Skip one unreadable creature only.
            }
        }

        // Only classify the final displayed set. Intermediate candidates may be
        // replaced by closer creatures, and need no attitude or intent reads.
        if (creatures != null) {
            long now = System.currentTimeMillis();
            boolean useIcons = settings.creatureIcons && icons != null;
            int iconSize = DynamicCreatureIcons.markerSize(settings); // Grows with map size (20-32 units).
            int shown = 0;
            // This world's per-tick store of viewer-independent creature reads (null = read directly).
            SharedReads shared = threats == null ? null : SharedReads.forScan(store);
            // Uncollected memories: one viewer read per scan; skipped entirely when none can be pending.
            boolean checkMemories = memories != null && memories.begin(store, playerRef, now);
            List<NearestNpcs.Candidate> pool = creatures.sorted();
            int index = 0;
            for (; index < pool.size(); index++) {
                if (shown >= creatures.shown) break; // Marker limit reached (nearest first).
                NearestNpcs.Candidate candidate = pool.get(index);
                try {
                    if (!candidate.ref().isValid()) continue;
                    NPCComponent npc = candidate.npc(); // Read during selection; no second lookup.
                    if (npc == null) continue;
                    DynamicMinimapColours.Key key = threats == null
                            ? colourFor(candidate.ref(), npc, playerRef, store)
                            : threats.classify(candidate.ref(), npc, playerRef, store, now,
                            hostileOnly ? ThreatCache.HIDDEN_TTL_MS : ThreatCache.TTL_MS, shared);
                    // Hostile-only: skip neutral and friendly creatures (attacking ones always show).
                    if (hostileOnly && key != HOSTILE && key != HOSTILE_ACTIVE) continue;
                    Color colour = settings.colours.awt(key, 255);
                    // Hostile and attacking creatures are drawn above other markers.
                    boolean threat = key == HOSTILE || key == HOSTILE_ACTIVE;
                    boolean memory = checkMemories && memories.pending(npc);
                    // Icons mode: the same threat colour edges the creature's face icon
                    // (the icon key itself is a cached map read per creature).
                    // Dynamic Creature Marker Size: smaller the further above or below the player.
                    int heightPercent = settings.creatureHeightPercent(candidate.heightGap());
                    markers.add(useIcons
                            ? DynamicMinimapMarker.creature(candidate.x(), candidate.z(),
                            icons.key(candidate.ref(), npc, store), colour, iconSize, threat, memory, heightPercent)
                            : DynamicMinimapMarker.creatureDot(candidate.x(), candidate.z(), colour, 7, threat, memory,
                            heightPercent));
                    shown++;
                } catch (RuntimeException ignored) { }
            }
            // Hostile-only pool members past the break keep their cached entries (map moves
            // only, no ECS reads), so crossing the cut-off does not force fresh classifications.
            for (; index < pool.size(); index++) {
                Ref<EntityStore> ref = pool.get(index).ref();
                if (threats != null) threats.carry(ref);
                if (icons != null) icons.carry(ref);
            }
            // Both caches keep only the creatures of this scan (the unused one empties itself).
            if (threats != null) threats.endScan();
            if (icons != null) icons.endScan();
        } else {
            // Creatures hidden: don't keep entity references (and old models) alive.
            if (threats != null) threats.clear();
            if (icons != null) icons.clear();
        }

        PlayerVisibility visibility = settings.showOtherPlayers ? PlayerVisibility.forViewer(store, playerRef) : null;
        if (visibility != null) {
            // Nearby player entities (spatial index, or a chunk scan as the fallback).
            List<Ref<EntityStore>> others = nearbyOrScan(store, playerPosition, radius, 0, false, fallback);
            addPlayers(markers, others, store, settings, visibility, playerIcons, playerX, playerZ, radiusSq);
        } else if (playerIcons != null) {
            playerIcons.clear(); // Players hidden: don't keep their entity references alive.
        }

        return markers;
    }

    /**
     * Hytale's own rule (HideEntitySystems.AdventurePlayerSystem): entities marked
     * HiddenFromAdventurePlayers are hidden from a viewer in Adventure mode, or from any viewer
     * whose "show entity markers" setting is off. False when unknown (nothing extra hidden).
     */
    private static boolean hidesMarkedEntities(Store<EntityStore> store, Ref<EntityStore> viewer) {
        try {
            Player player = store.getComponent(viewer, Player.getComponentType());
            if (player != null && player.getGameMode() == GameMode.Adventure) return true;
            var playerSettings = store.getComponent(viewer,
                    PlayerSettings.getComponentType());
            return playerSettings != null && !playerSettings.showEntityMarkers();
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    /**
     * Adds a marker for each visible player: a head icon (or dot) edged in the player colour, or
     * in the attacking colour while that player has hit the viewer in the last 15 s (PvP).
     * Dead players are left off until they respawn. World thread.
     */
    private static void addPlayers(List<DynamicMinimapMarker> markers, List<Ref<EntityStore>> others,
                                   Store<EntityStore> store, DynamicMinimapSetting settings, PlayerVisibility visibility,
                                   DynamicCreatureIcons.PlayerKeyCache playerIcons,
                                   double playerX, double playerZ, double radiusSq) {
        Color playerColour = settings.colours.awt(PLAYERS, 255);
        Color attackingColour = settings.colours.awt(HOSTILE_ACTIVE, 255);
        boolean useIcons = settings.playerIcons && playerIcons != null;
        // Players stand out a little from creature icons of the same map size.
        int iconSize = DynamicCreatureIcons.markerSize(settings) + 2;
        // Most of the time nobody has hit the viewer: skip the per-player lookups entirely.
        boolean attacked = PlayerAttacks.anyAttackers(visibility.viewer);
        long now = attacked ? System.currentTimeMillis() : 0L;
        for (Ref<EntityStore> other : others) {
            try {
                if (!other.isValid()) continue;
                TransformComponent transform = store.getComponent(other, TransformComponent.getComponentType());
                // Both sources (player spatial index: Player+Transform; fallback: Player chunks)
                // only hold Player entities, so no separate Player lookup is needed.
                if (transform == null) continue;
                Vector3d position = transform.getPosition();
                double dx = position.x() - playerX, dz = position.z() - playerZ;
                double distance = dx * dx + dz * dz;
                // Cheap distance test first; visibility lookups only for candidates.
                if (distance < .01 || distance > radiusSq) continue;
                PlayerRef ref = store.getComponent(other, PlayerRef.getComponentType());
                if (!visibility.visible(ref, store.getComponent(other, Spectating.getComponentType()) != null)) continue;
                // Dead (death screen): no marker until they respawn.
                if (store.getComponent(other, DeathComponent.getComponentType()) != null) continue;
                boolean attacking = attacked && PlayerAttacks.isAttacking(visibility.viewer, ref.getUuid(), now);
                Color colour = attacking ? attackingColour : playerColour;
                markers.add(useIcons
                        ? DynamicMinimapMarker.player(position.x(), position.z(),
                        playerIcons.key(other, ref.getUsername(), store, settings.playerIconHelmets), colour, iconSize)
                        : DynamicMinimapMarker.playerDot(position.x(), position.z(), colour, 11));
            } catch (RuntimeException ignored) { }
        }
        // Keep only the players of this scan (dots mode empties it).
        if (playerIcons != null) playerIcons.endScan();
    }

    /**
     * Mirrors Hytale's own world-map player rules (OtherPlayersMarkerProvider): players are
     * omitted when the world hides them, when the viewer has them hidden, or when they are
     * spectating and the viewer is not. Also follows the world map's player privacy (the
     * viewer's map player filter, and BetterMap's Hide Players and radar; see
     * NativeWorldMapIntegration.PlayerMapRules). Built once per scan so per-player checks stay cheap.
     */
    static final class PlayerVisibility {
        private final UUID viewer;
        private final HiddenPlayersManager hidden;
        private final boolean viewerSpectating;
        /** World-map player privacy (map filter, BetterMap Hide Players / radar); OPEN = none. */
        private final NativeWorldMapIntegration.PlayerMapRules mapRules;

        private PlayerVisibility(UUID viewer,
                                 HiddenPlayersManager hidden,
                                 boolean viewerSpectating,
                                 NativeWorldMapIntegration.PlayerMapRules mapRules) {
            this.viewer = viewer; this.hidden = hidden; this.viewerSpectating = viewerSpectating; this.mapRules = mapRules;
        }

        /** Null means no other players may be shown to this viewer at all. */
        static PlayerVisibility forViewer(Store<EntityStore> store, Ref<EntityStore> viewerRef) {
            try {
                var world = store.getExternalData().getWorld();
                if (world != null && !world.getGameplayConfig().getWorldMapConfig().isDisplayPlayers()) return null;
                PlayerRef viewer = store.getComponent(viewerRef, PlayerRef.getComponentType());
                if (viewer == null) return null; // Cannot evaluate privacy: fail closed.
                // The same player privacy the world map applies (incl. BetterMap's), once per scan.
                var mapRules = NativeWorldMapIntegration.playerMapRules(
                        world, store.getComponent(viewerRef, Player.getComponentType()), viewer);
                if (mapRules.none()) return null; // The world map shows no players: skip the player scan.
                return new PlayerVisibility(viewer.getUuid(), viewer.getHiddenPlayersManager(),
                        store.getComponent(viewerRef, Spectating.getComponentType()) != null, mapRules);
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        /** True when the viewer may see this player on the minimap (see {@link #forViewer}). */
        boolean visible(PlayerRef other, boolean otherSpectating) {
            if (other == null || other.getUuid() == null || other.getUuid().equals(this.viewer)) return false;
            if (otherSpectating && !this.viewerSpectating) return false;
            if (this.hidden != null && this.hidden.isPlayerHidden(other.getUuid())) return false;
            return this.mapRules.allows(other);
        }
    }

    /**
     * Which creatures still hold a memory for one viewer to collect (Hytale's adventure memories).
     * A creature's role either has a memory or not; its id is the role's memories name override,
     * else the role name (as NPCMemory does). A memory is no longer pending once the viewer carries
     * it, or once anyone has handed it in at the Forgotten Temple (handed-in memories are
     * server-wide). Nothing is pending outside Adventure mode or before the viewer has unlocked
     * memories (capacity 0), because the game would not award one then.
     *
     * <p>Cost per scan: one or two component reads for the viewer, then a cached lookup and two
     * hash-set checks per displayed creature. The server-wide handed-in list is copied at most
     * once a second (shared by every viewer). If the memories plugin is missing or fails, the
     * feature turns itself off. World thread only (per instance).
     */
    public static final class PendingMemories {
        /** The handed-in list is re-read at most this often (unless a viewer's carried list changes). */
        private static final long RECORDED_REFRESH_MS = 1000L;
        /** Role name -> memory id ("" when the role has no memory). Role types are finite; capped anyway. */
        private static final ConcurrentHashMap<String, String> ROLE_MEMORY = new ConcurrentHashMap<>();
        private static final int ROLE_CACHE_MAX = 4096;
        /** Server-wide handed-in memory ids, replaced (never modified) on refresh. */
        private static volatile Set<String> recorded = Set.of();
        private static volatile long recordedAt;
        /** False once the memories plugin turned out to be missing or incompatible. */
        private static volatile boolean available = true;

        /** This viewer's carried memory ids, rebuilt only when their carried list changes. */
        private Set<String> carried = Set.of();
        private Object carriedSource;
        private int carriedSize = -1;
        /** True for this scan when the viewer can collect memories at all. */
        private boolean active;

        /**
         * Reads the viewer's memory state for this scan. Returns false (skip all checks) when
         * nothing can be pending: not in Adventure mode, memories locked, or no memories plugin.
         */
        boolean begin(Store<EntityStore> store, Ref<EntityStore> viewer, long now) {
            this.active = false;
            if (!available) return false;
            try {
                var plugin = MemoriesPlugin.get();
                var type = plugin == null ? null : plugin.getPlayerMemoriesComponentType();
                if (type == null) return false;
                Player player = store.getComponent(viewer, Player.getComponentType());
                if (player == null || player.getGameMode() != GameMode.Adventure) return false;
                var memories = store.getComponent(viewer, type);
                if (memories == null || memories.getMemoriesCapacity() <= 0) return false;
                // Carried list: an unmodifiable view; rebuild the ids only when it changed size.
                Set<Memory> held = memories.getRecordedMemories();
                boolean changed = memories != this.carriedSource || held.size() != this.carriedSize;
                if (changed) {
                    this.carried = idsOf(held);
                    this.carriedSource = memories;
                    this.carriedSize = held.size();
                }
                // A change (pick-up or hand-in) refreshes the handed-in list at once, so a memory
                // just handed in never shows as pending in between.
                if (changed || now - recordedAt >= RECORDED_REFRESH_MS) refreshRecorded(plugin, now);
                this.active = true;
                return true;
            } catch (RuntimeException failure) {
                return false;
            } catch (LinkageError failure) {
                available = false; // Memories plugin absent or changed: stop trying.
                return false;
            }
        }

        /** True when this creature still holds a memory for the viewer (after a true {@link #begin}). */
        boolean pending(NPCComponent npc) {
            if (!this.active) return false;
            String id = memoryId(npc);
            return id != null && !this.carried.contains(id) && !recorded.contains(id);
        }

        /** Forgets the viewer's carried list (world change); the shared caches stay. */
        void clear() {
            this.carried = Set.of();
            this.carriedSource = null;
            this.carriedSize = -1;
            this.active = false;
        }

        /** The creature's memory id, or null when its role has none (or is not loaded yet). */
        private static String memoryId(NPCComponent npc) {
            String roleName = npc.getRoleName();
            if (roleName == null) return null;
            String id = ROLE_MEMORY.get(roleName);
            if (id == null) {
                Role role = npc.getRole();
                if (role == null) return null; // Not cached: the role may still be loading.
                String override = role.isMemory() ? role.getMemoriesNameOverride() : null;
                id = !role.isMemory() ? "" : override != null && !override.isEmpty() ? override : roleName;
                DapperMapUtil.putBounded(ROLE_MEMORY, roleName, id, ROLE_CACHE_MAX);
            }
            return id.isEmpty() ? null : id;
        }

        /** Copies the server-wide handed-in ids (the plugin copies its set under its own read lock). */
        private static synchronized void refreshRecorded(
                MemoriesPlugin plugin, long now) {
            if (now == recordedAt) return; // Another viewer refreshed it this same moment.
            recorded = idsOf(plugin.getRecordedMemories());
            recordedAt = now;
        }

        /** NPC memory ids in a set of memories (other memory kinds are ignored). */
        private static Set<String> idsOf(Collection<Memory> memories) {
            if (memories.isEmpty()) return Set.of();
            HashSet<String> ids = new HashSet<>(memories.size() * 2);
            for (var memory : memories) {
                if (memory instanceof NPCMemory npcMemory
                        && npcMemory.getId() != null) ids.add(npcMemory.getId());
            }
            return ids;
        }
    }

    /**
     * Which players have recently hit which (PvP). A viewer's minimap shows a player who hit
     * them in the attacking colour until that player has not hit them for {@link #HOLD_MS}, or
     * dies. Filled by an ECS damage system that runs after Hytale's own filters, so cancelled
     * hits (PvP off in the world, spawn protection, invulnerable players) never count.
     * Hits land on world threads and are read on others: concurrent maps, a few entries each.
     */
    public static final class PlayerAttacks {
        /** A player stays "attacking" this long after their last hit on the viewer. */
        static final long HOLD_MS = 15_000L;
        /** Victim -> (attacker -> time of the attacker's last hit on them). */
        private static final ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, Long>> HITS = new ConcurrentHashMap<>();

        private PlayerAttacks() { }

        /** Registers the damage and death systems; called once from plugin setup. */
        public static void register(ComponentRegistryProxy<EntityStore> registry) {
            registry.registerSystem(new HitSystem());
            registry.registerSystem(new DeathSystem());
            registry.registerSystem(new SharedReads.TickSystem());
        }

        /** Remembers that one player hit another, so the attacker is shown as attacking. */
        static void recordHit(UUID victim, UUID attacker, long now) {
            var attackers = HITS.computeIfAbsent(victim, ignored -> new ConcurrentHashMap<>());
            attackers.values().removeIf(hitMs -> now - hitMs >= HOLD_MS); // Small map: drop stale hits here.
            attackers.put(attacker, now);
        }

        /** True while {@code attacker} has hit {@code victim} within the last HOLD_MS. */
        static boolean isAttacking(UUID victim, UUID attacker, long now) {
            var attackers = victim == null || attacker == null ? null : HITS.get(victim);
            Long lastHitMs = attackers == null ? null : attackers.get(attacker);
            if (lastHitMs == null) return false;
            if (now - lastHitMs < HOLD_MS) return true;
            attackers.remove(attacker, lastHitMs); // Expired: forget it.
            return false;
        }

        /** True when anyone has hit {@code victim} recently (skips per-player lookups otherwise). */
        static boolean anyAttackers(UUID victim) {
            var attackers = victim == null ? null : HITS.get(victim);
            return attackers != null && !attackers.isEmpty();
        }

        /** A dying player stops counting as anyone's attacker. */
        static void attackerDied(UUID attacker) {
            for (var attackers : HITS.values()) attackers.remove(attacker);
        }

        /** The player left: forget hits on them and by them. */
        public static void forget(UUID player) {
            if (player == null) return;
            HITS.remove(player);
            attackerDied(player);
        }

        /** Records player-on-player hits (projectiles count for their shooter). World thread. */
        static final class HitSystem extends DamageEventSystem {
            @Override public Query<EntityStore> getQuery() {
                return PlayerRef.getComponentType();
            }

            /** Inspect group: runs after the filters, so only damage that really lands is seen. */
            @Override public SystemGroup<EntityStore> getGroup() {
                return DamageModule.get().getInspectDamageGroup();
            }

            @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk,
                                         Store<EntityStore> store, CommandBuffer<EntityStore> buffer,
                                         Damage damage) {
                try {
                    // Cheapest test first: most damage is from creatures, falls or the world.
                    if (!(damage.getSource() instanceof Damage.EntitySource source)) return;
                    Ref<EntityStore> attackerRef = source.getRef();
                    if (attackerRef == null || !attackerRef.isValid()) return;
                    PlayerRef attacker = buffer.getComponent(attackerRef, PlayerRef.getComponentType());
                    if (attacker == null) return; // Not a player.
                    PlayerRef victim = chunk.getComponent(index, PlayerRef.getComponentType());
                    if (victim == null || victim.getUuid() == null || attacker.getUuid() == null
                            || victim.getUuid().equals(attacker.getUuid())) return;
                    var world = store.getExternalData().getWorld();
                    if (world != null && !world.getWorldConfig().isPvpEnabled()) return; // Belt and braces: PvP off.
                    recordHit(victim.getUuid(), attacker.getUuid(), System.currentTimeMillis());
                } catch (RuntimeException ignored) {
                    // Never disturb the damage pipeline.
                }
            }
        }

        /** Clears a player's attacks on everyone when they die. World thread. */
        static final class DeathSystem extends DeathSystems.OnDeathSystem {
            @Override public Query<EntityStore> getQuery() {
                return PlayerRef.getComponentType();
            }

            @Override public void onComponentAdded(Ref<EntityStore> ref, DeathComponent death,
                                                   Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
                try {
                    if (HITS.isEmpty()) return;
                    PlayerRef player = buffer.getComponent(ref, PlayerRef.getComponentType());
                    if (player != null && player.getUuid() != null) attackerDied(player.getUuid());
                } catch (RuntimeException ignored) { }
            }
        }
    }

    /** Native spatial indices are rebuilt by Hytale every tick. Query a slightly padded cylinder first,
     * then apply the original exact radius/height checks to current transforms.
     * No vertical filter means all elevations, not a three-dimensional sphere. */
    private static List<Ref<EntityStore>> nearby(Store<EntityStore> store, Vector3d position,
                                                 double radius, double height, boolean npc) {
        try {
            SpatialResource<Ref<EntityStore>, EntityStore> resource;
            if (npc) {
                var plugin = NPCPlugin.get();
                if (plugin == null || plugin.getNpcSpatialResource() == null) return null;
                resource = store.getResource(plugin.getNpcSpatialResource());
            } else {
                var module = EntityModule.get();
                if (module == null || module.getPlayerSpatialResourceType() == null) return null;
                resource = store.getResource(module.getPlayerSpatialResourceType());
            }
            if (resource == null || resource.getSpatialStructure() == null) return null;
            return collectNearby(resource.getSpatialStructure(), position, radius, height);
        } catch (RuntimeException | LinkageError ignored) {
            return null; // Compatibility/startup fallback retains the original chunk scan.
        }
    }

    /**
     * NPC ({@code npc}) or player entities near {@code position}: from the spatial index when
     * available, otherwise (startup, or a server change) every such entity within the horizontal
     * radius, found by a chunk scan at most every 2 s (see {@link FallbackScans}). Callers apply the
     * exact radius and height checks to current positions, and skip entities that have gone.
     */
    private static List<Ref<EntityStore>> nearbyOrScan(Store<EntityStore> store, Vector3d position,
                                                       double radius, double height, boolean npc,
                                                       FallbackScans fallback) {
        List<Ref<EntityStore>> indexed = nearby(store, position, radius, height, npc);
        if (indexed != null) {
            fallback.keep(npc, null); // Index working: hold no old entity references.
            return indexed;
        }
        double x = position.x(), z = position.z();
        long now = System.currentTimeMillis();
        FallbackScans.Scan last = fallback.last(npc);
        if (last != null && last.covers(store, x, z, radius, now)) return last.found();
        // Scanned a little wider than asked, so the result stays right while the player moves.
        double scanRadius = radius + FallbackScans.SLACK, radiusSq = scanRadius * scanRadius;
        List<Ref<EntityStore>> found = new ArrayList<>();
        try {
            // NPCComponent is the authoritative NPC component from 0.8.0-pre.6 on. Looked up inside the
            // try: it fails while Hytale's NPC plugin isn't there, which must not hide players too.
            Query<EntityStore> type =
                    npc ? NPCComponent.getComponentType() : Player.getComponentType();
            store.forEachChunk(type, (chunk, commandBuffer) -> {
                for (int i = 0; i < chunk.size(); ++i) {
                    try {
                        TransformComponent transform = chunk.getComponent(i, TransformComponent.getComponentType());
                        if (transform == null) continue;
                        Vector3d entityPosition = transform.getPosition();
                        double dx = entityPosition.x() - x, dz = entityPosition.z() - z;
                        if (dx * dx + dz * dz <= radiusSq) found.add(chunk.getReferenceTo(i));
                    } catch (Exception ignored) {
                        // One unreadable entity must not end the chunk scan.
                    }
                }
            });
        } catch (Exception ignored) {
            // Store not readable: only the markers found so far, until the next chunk scan.
        }
        fallback.keep(npc, new FallbackScans.Scan(store, x, z, radius, now, found));
        return found;
    }

    /**
     * One viewer's last chunk scans, reused for {@link #MAX_AGE_MS}. A chunk scan reads every creature
     * (or player) in the world, for each viewer, so without this a server whose spatial index stopped
     * working would run it up to 20 times a second per player. Empty while the index works, which is
     * always the case on a normal 0.8 server. World thread only.
     */
    static final class FallbackScans {
        private static final long MAX_AGE_MS = 2000L;
        /** Extra blocks scanned around the radius; moving further than this (a teleport) scans again at once. */
        private static final double SLACK = 32.0D;

        /** What a chunk scan centred on (x, z) found, and when. */
        private record Scan(Store<EntityStore> store, double x, double z, double radius, long atMs,
                            List<Ref<EntityStore>> found) {
            /** True while this result still answers a query of the same world, near the same place. */
            boolean covers(Store<EntityStore> store, double x, double z, double radius, long now) {
                double dx = x - this.x, dz = z - this.z;
                return this.store == store && now - this.atMs < MAX_AGE_MS && radius <= this.radius
                        && dx * dx + dz * dz <= SLACK * SLACK;
            }
        }

        private Scan creatures, players;

        private Scan last(boolean npc) { return npc ? this.creatures : this.players; }

        private void keep(boolean npc, Scan scan) {
            if (npc) this.creatures = scan; else this.players = scan;
        }

        /** Drops both results and the entity references they hold (the viewer left the world). */
        void clear() { this.creatures = this.players = null; }
    }

    /** Hytale rebuilds the spatial indices every world tick, so indexed positions are at most one tick old. */
    private static final double INDEX_SLACK = 8.0;

    /**
     * Entities near a position from one of Hytale's spatial indexes, including a little slack:
     * callers check the exact distance afterwards.
     */
    static <T> List<T> collectNearby(SpatialStructure<T> structure,
                                     Vector3d position, double radius, double height) {
        // Cylinder: horizontal circle plus a vertical band. collectCylinder takes the FULL
        // height (it tests |dy| <= height / 2); no vertical filter means every elevation.
        double fullHeight = height > 0 ? 2.0 * (height + INDEX_SLACK) : Double.MAX_VALUE;
        List<T> result = new ArrayList<>(64);
        structure.collectCylinder(position, radius + INDEX_SLACK, fullHeight, result);
        return result;
    }

    /** A role parameter name usable in {"Compute": name}; compiled once (role JSON is read on the render pool). */
    private static final Pattern PARAMETER_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** Retains positions/references only; expensive AI inspection follows selection. */
    static final class NearestNpcs {
        /** {@code heightGap}: blocks above (+) or below (-) the player, for Dynamic Creature Marker Size. */
        record Candidate(Ref<EntityStore> ref, NPCComponent npc, double x, double z, double heightGap,
                         double distanceSquared) { }
        /** Hostile-only pool: 4x the marker limit, capped so classification work stays bounded. */
        private static final int HOSTILE_POOL_FACTOR = 4, HOSTILE_POOL_MAX = 128;
        /** Markers to show (16/32/64); {@code limit} is how many nearest candidates are kept. */
        final int shown;
        private final int limit;
        private final double x, z;
        private static final Comparator<Candidate> NEAREST = Comparator.comparingDouble(Candidate::distanceSquared);
        private final PriorityQueue<Candidate> candidates;
        NearestNpcs(int limit, boolean hostileOnly, double x, double z) {
            this.shown = DynamicMinimapSetting.isCreatureLimit(limit) ? limit : DynamicMinimapSetting.CREATURE_LIMITS[0];
            this.limit = hostileOnly ? Math.min(this.shown * HOSTILE_POOL_FACTOR, HOSTILE_POOL_MAX) : this.shown;
            this.x = x;
            this.z = z;
            candidates = new PriorityQueue<>(this.limit, NEAREST.reversed());
        }
        private double distance(double markerX, double markerZ) {
            double dx = markerX - x, dz = markerZ - z;
            return dx * dx + dz * dz;
        }
        /** Cheap test before the costlier checks: would this position make the list right now? */
        boolean wouldAccept(double markerX, double markerZ) {
            return candidates.size() < limit || distance(markerX, markerZ) < candidates.peek().distanceSquared();
        }
        /** Adds a creature, dropping the furthest one when the list is full. */
        void add(Ref<EntityStore> ref, NPCComponent npc, double markerX, double markerZ, double heightGap) {
            double distance = distance(markerX, markerZ);
            if (candidates.size() >= limit) {
                if (distance >= candidates.peek().distanceSquared()) return;
                candidates.poll();
            }
            candidates.add(new Candidate(ref, npc, markerX, markerZ, heightGap, distance));
        }
        /** The kept creatures, nearest first. */
        List<Candidate> sorted() {
            var result = new ArrayList<>(candidates);
            result.sort(NEAREST);
            return result;
        }
    }

    /**
     * Per-viewer cache of creature threat colours. Full classification (attitude cache,
     * AI state, combat state, role profile and behaviour-tree inspection) is the most
     * expensive part of a marker scan, so a result is reused for up to {@link #TTL_MS}.
     *
     * <p>Attack responsiveness is preserved by a cheap "engagement" fingerprint read on
     * every scan: whether the creature's locked target is this player, whether it is
     * executing an attack, and whether its current movement is aimed at this player. Any
     * change to that fingerprint (a creature starting or stopping an attack on the player)
     * forces an immediate reclassification on that same scan.
     *
     * <p>Only creatures classified in the latest scan are kept, so the cache is bounded by the
     * candidate pool (the marker limit, or up to 128 in hostile-only mode) and never retains
     * removed entities. World thread only.
     */
    public static final class ThreatCache {
        static final long TTL_MS = 750L;
        /**
         * Hostile-only mode: neutral/friendly results (hidden markers) are re-checked less often.
         * A creature turning on the player still changes its engagement and shows at once.
         */
        static final long HIDDEN_TTL_MS = 2000L;
        private record Entry(DynamicMinimapColours.Key key, int engagement, long expiresAt) { }
        private final DapperMapUtil.ScanCache<Ref<EntityStore>, Entry> entries = new DapperMapUtil.ScanCache<>();

        /**
         * The creature's threat colour for this player: the remembered one, or a new classification
         * when it has expired or the creature's engagement with the player changed.
         */
        DynamicMinimapColours.Key classify(Ref<EntityStore> npcRef, NPCComponent npc, Ref<EntityStore> playerRef,
                                           ComponentAccessor<EntityStore> accessor, long now, long passiveTtl,
                                           SharedReads shared) {
            // Raw creature reads (locked target, attack state, motion target): shared by every
            // viewer's scan in this world tick, or read now. Copied to locals before any reuse.
            SharedReads.Npc raw = SharedReads.read(shared, npcRef, npc, accessor);
            Ref<EntityStore> lockedTarget = raw.lockedTarget();
            boolean executingAttack = raw.executingAttack;
            // The viewer-dependent "engaging ME" comparison stays per viewer.
            int engagement = engagement(playerRef, lockedTarget, executingAttack, raw.motionTarget);
            Entry cached = this.entries.previous(npcRef);
            if (cached == null || cached.engagement() != engagement || now >= cached.expiresAt()) {
                NpcThreatProfile profile = profileOf(npc);
                DynamicMinimapColours.Key key = colourFor(npcRef, npc, playerRef, accessor, lockedTarget,
                        executingAttack, profile);
                // Provisional result: a creature's first check (its attitude towards the player
                // may not be set up yet) or one made while its species profile is still loading.
                // It is checked again on the next scan instead of being kept for the full TTL,
                // so a hostile creature shows as hostile almost as soon as it appears.
                boolean provisional = cached == null || profile == NpcThreatProfile.LOADING;
                long ttl = provisional ? 0L : key == HOSTILE || key == HOSTILE_ACTIVE ? TTL_MS : passiveTtl;
                cached = new Entry(key, engagement, now + ttl);
            }
            this.entries.keep(npcRef, cached);
            return cached.key();
        }

        /** Keeps a pool member's entry for the next scan without classifying it. */
        void carry(Ref<EntityStore> npcRef) { this.entries.carry(npcRef); }

        /** Keeps only creatures seen in the scan just finished. */
        void endScan() { this.entries.endScan(); }

        /** Forgets every creature (creatures hidden, or the player changed world). */
        void clear() { this.entries.clear(); }

        /** Bit 0: locked onto player; bit 1: executing an attack; bit 2: moving at player. */
        private static int engagement(Ref<EntityStore> playerRef, Ref<EntityStore> lockedTarget,
                                      boolean executingAttack, Ref<EntityStore> motionTarget) {
            int bits = sameEntity(lockedTarget, playerRef) ? 1 : 0;
            if (executingAttack) bits |= 2;
            if (sameEntity(motionTarget, playerRef)) bits |= 4;
            return bits;
        }
    }

    /**
     * Viewer-independent raw creature reads (locked target, executing-attack flag, current
     * body-motion target), read once per creature per world tick and shared by every viewer's
     * scan in that tick. Viewer-specific checks (is the target ME, attitude, overrides) stay per
     * viewer. One instance per world thread (ThreadLocal), stamped with the store and world
     * tick, and also cleared at the start of every entity-store tick: World.tick drains its task
     * queue before the entity-store tick, between it and the chunk-store tick, and after (all under
     * the same tick number), and NPC AI changes only inside the entity-store tick. Values are never reused across ticks or worlds. World thread only; bounded.
     */
    static final class SharedReads {
        /** The reads of one creature. {@code lockedTarget} is raw: validity is re-checked at use. */
        static final class Npc {
            private Ref<EntityStore> lockedTarget;
            boolean executingAttack;
            Ref<EntityStore> motionTarget;

            /** Locked target if still valid (as getLockedTarget returns it), else null. */
            Ref<EntityStore> lockedTarget() {
                return lockedTarget != null && lockedTarget.isValid() ? lockedTarget : null;
            }
        }

        /** Entries per world tick (pools are at most 128 per viewer); further creatures read directly. */
        private static final int MAX_ENTRIES = 1024;
        private static final ThreadLocal<SharedReads> LOCAL = new ThreadLocal<>();
        private final HashMap<Ref<EntityStore>, Npc> reads = new HashMap<>();
        /** Reused for direct reads (solo world or full map); consumed before the next read. */
        private final Npc scratch = new Npc();
        private Store<EntityStore> store;
        private long tick = Long.MIN_VALUE;
        /** Set by the store tick: NPC state may have changed under the same world tick number. */
        private boolean stale = true;
        /** Sharing only pays off with more than one player in the world. */
        private boolean sharing;

        private SharedReads() { }

        /** This world thread's reads for a scan of {@code store}; null when not on its world thread. */
        static SharedReads forScan(Store<EntityStore> store) {
            try {
                var world = store.getExternalData().getWorld();
                if (world == null || !world.isInThread()) return null;
                SharedReads reads = LOCAL.get();
                if (reads == null) LOCAL.set(reads = new SharedReads());
                long tick = world.getTick();
                if (reads.stale || reads.store != store || reads.tick != tick) {
                    reads.reads.clear();
                    reads.store = store;
                    reads.tick = tick;
                    reads.stale = false;
                }
                reads.sharing = world.getPlayerCount() > 1;
                return reads;
            } catch (RuntimeException | LinkageError ignored) {
                return null;
            }
        }

        /** The creature's raw reads: shared for this tick when possible, otherwise read now. */
        static Npc read(SharedReads shared, Ref<EntityStore> npcRef, NPCComponent npc, ComponentAccessor<EntityStore> accessor) {
            if (shared == null) return fill(new Npc(), npcRef, npc, accessor);
            if (!shared.sharing) return fill(shared.scratch, npcRef, npc, accessor);
            Npc reads = shared.reads.get(npcRef);
            if (reads != null) return reads;
            if (shared.reads.size() >= MAX_ENTRIES) return fill(shared.scratch, npcRef, npc, accessor);
            reads = fill(new Npc(), npcRef, npc, accessor);
            shared.reads.put(npcRef, reads);
            return reads;
        }

        /** The same reads, in the same order, as the per-viewer code made before sharing. */
        private static Npc fill(Npc reads, Ref<EntityStore> npcRef, NPCComponent npc, ComponentAccessor<EntityStore> accessor) {
            reads.lockedTarget = rawLockedTarget(npcRef, accessor);
            reads.executingAttack = isExecutingAttack(npcRef, accessor);
            Ref<EntityStore> target = null;
            try {
                Role role = npc.getRole();
                BodyMotion motion = role == null ? null : role.getLastBodySteeringMotion();
                if (motion != null) target = motion.getDesiredTargetEntity();
            } catch (RuntimeException | LinkageError ignored) { }
            reads.motionTarget = target;
            return reads;
        }

        /** Runs inside every entity-store tick (world thread, no scan runs meanwhile): drops the reads
         * so no viewer after the tick sees pre-tick AI state. Paused worlds skip it (NPCs are frozen). */
        static final class TickSystem extends TickingSystem<EntityStore> {
            @Override public void tick(float dt, int systemIndex, Store<EntityStore> store) {
                SharedReads reads = LOCAL.get();
                if (reads != null && !reads.stale) {
                    reads.reads.clear(); // Also releases the entity references.
                    reads.stale = true;
                }
            }
        }
    }

    /** Full threat classification, reading the creature's locked target and attack state itself. */
    private static DynamicMinimapColours.Key colourFor(Ref<EntityStore> npcRef, NPCComponent npc,
                                                       Ref<EntityStore> playerRef, ComponentAccessor<EntityStore> accessor) {
        return colourFor(npcRef, npc, playerRef, accessor,
                getLockedTarget(npcRef, accessor), isExecutingAttack(npcRef, accessor), profileOf(npc));
    }

    /** The creature's role threat profile (UNKNOWN when it can't be read). */
    private static NpcThreatProfile profileOf(NPCComponent npc) {
        try { return NpcThreatClassifier.profileFor(npc.getRoleIndex()); }
        catch (RuntimeException | LinkageError ignored) { return NpcThreatProfile.UNKNOWN; }
    }

    /** True while the creature is executing an attack (false when unknown). */
    private static boolean isExecutingAttack(Ref<EntityStore> npcRef, ComponentAccessor<EntityStore> accessor) {
        try {
            CombatSupport support = CombatSupport.get(npcRef, accessor);
            return support != null && support.isExecutingAttack();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Full threat classification with the locked target, attack state and role profile already read. */
    private static DynamicMinimapColours.Key colourFor(Ref<EntityStore> npcRef, NPCComponent npc,
                                                       Ref<EntityStore> playerRef, ComponentAccessor<EntityStore> accessor,
                                                       Ref<EntityStore> lockedTarget, boolean executingAttack,
                                                       NpcThreatProfile profile) {
        try {
            if (playerRef == null || !playerRef.isValid()) return NEUTRAL;
            WorldSupport worldSupport = WorldSupport.get(npcRef, accessor);
            Attitude dynamicAttitude = null;
            if (worldSupport != null) {
                try {
                    // Native lookup requires lazy cache setup, including passive roles
                    // whose own AI never requests an attitude sensor.
                    worldSupport.requireAttitudeCache();
                    dynamicAttitude = worldSupport.getAttitude(npcRef, playerRef, accessor);
                } catch (Exception ignored) { }
            }
            Attitude defaultAttitude = worldSupport == null ? null : worldSupport.getDefaultPlayerAttitude();
            Attitude override = worldSupport == null ? null : worldSupport.getOverriddenAttitude(playerRef);
            boolean targetingPlayer = sameEntity(lockedTarget, playerRef);
            String state = null;
            try {
                StateSupport support = StateSupport.get(npcRef, accessor);
                if (support != null) state = support.getStateName();
            } catch (RuntimeException ignored) { }
            var signals = NpcBehaviourSignals.capture(npc.getRole(), npc.getRoleIndex(), playerRef, lockedTarget, npcRef, accessor);
            return NpcThreatClassifier.classify(profile, dynamicAttitude, defaultAttitude,
                    override, targetingPlayer, state, executingAttack, signals);
        } catch (RuntimeException | LinkageError ignored) { // LinkageError: server API changed under us.
            return NEUTRAL;
        }
    }

    private static Ref<EntityStore> getLockedTarget(Ref<EntityStore> npcRef, ComponentAccessor<EntityStore> accessor) {
        Ref<EntityStore> target = rawLockedTarget(npcRef, accessor);
        return target != null && target.isValid() ? target : null;
    }

    /** The creature's "LockedTarget" slot as stored (validity not checked), or null. */
    private static Ref<EntityStore> rawLockedTarget(Ref<EntityStore> npcRef, ComponentAccessor<EntityStore> accessor) {
        try {
            MarkedEntitySupport markedEntitySupport = MarkedEntitySupport.get(npcRef, accessor);
            return markedEntitySupport == null ? null : markedEntitySupport.getMarkedEntityRef("LockedTarget");
        } catch (Exception ignored) {
            return null;
        }
    }

    /** True when both references are live and point at the same entity. */
    private static boolean sameEntity(Ref<EntityStore> first, Ref<EntityStore> second) {
        return first != null && second != null && first.isValid() && second.isValid() && first.equals(second);
    }


    /** Runtime evidence from the built AI, including third-party JSON roles.
     * Never invokes sensors/actions or derives fleeing from a velocity or back-off flag. */
    static final class NpcBehaviourSignals {
        enum Capability { NO_OFFENSE, ATTACK_CAPABLE, UNKNOWN }
        enum Intent { TOWARDS_PLAYER, CHARGE_PLAYER, AWAY_FROM_PLAYER, OTHER }
        record Signals(Capability capability, Intent intent, boolean activeAttackTargetPlayer, String motion) {
            static final Signals UNKNOWN = new Signals(Capability.UNKNOWN, Intent.OTHER, false, "unavailable");
        }
        private record Tree(WeakReference<Instruction> root, Capability capability, List<WeakReference<ActionAttack>> attacks) { }
        private static final Map<Role, Tree> TREES = Collections.synchronizedMap(new WeakHashMap<>());
        // Instruction's public annotated enumeration can hide child instructions when a
        // node has both motions/actions and children. Read these two containers explicitly.
        // This version-bound bridge is read-only and fails to UNKNOWN if inaccessible.
        private static final Field CHILDREN = instructionField("instructionList");
        private static final Field ACTIONS = instructionField("actions");

        private NpcBehaviourSignals() { }

        /**
         * What the creature is doing now: whether it can attack at all, where it is moving in
         * relation to this player, and whether an attack on this player is running. Returns UNKNOWN,
         * never an exception, when Hytale's AI objects can't be read.
         */
        static Signals capture(Role role, int roleIndex, Ref<EntityStore> player, Ref<EntityStore> lockedTarget,
                               Ref<EntityStore> npcRef, ComponentAccessor<EntityStore> accessor) {
            if (role == null) return Signals.UNKNOWN;
            final Tree tree;
            try { tree = tree(role, roleIndex); }
            catch (RuntimeException | LinkageError ignored) { return Signals.UNKNOWN; }
            boolean activeAttackPlayer = false;
            try {
                for (WeakReference<ActionAttack> reference : tree.attacks) {
                    ActionAttack action = reference.get();
                    // This is only positive evidence while an action remains activated.
                    // Blocking lists deactivate completed actions in the same cycle; false
                    // does not mean no attack. isTriggered() is remembered, not live intent.
                    if (action != null && action.isActivated() && sameEntity(targetFromParents(action), player)) {
                        activeAttackPlayer = true;
                        break;
                    }
                }
                BodyMotion motion = role.getLastBodySteeringMotion();
                if (motion == null) return new Signals(tree.capability, Intent.OTHER, activeAttackPlayer, "none");
                Ref<EntityStore> target = motion.getDesiredTargetEntity();
                if (target == null) target = targetFromParents(motion);
                Intent intent = Intent.OTHER;
                if (motion instanceof BodyMotionFind && sameEntity(target, player)) intent = Intent.TOWARDS_PLAYER;
                if (motion instanceof BodyMotionCharge charge && sameEntity(target, player) && chargeEngaged(charge))
                    intent = Intent.CHARGE_PLAYER;
                if (motion instanceof BodyMotionMaintainDistance && sameEntity(target, player)) {
                    TransformComponent npcTransform = accessor.getComponent(npcRef, TransformComponent.getComponentType());
                    TransformComponent playerTransform = accessor.getComponent(player, TransformComponent.getComponentType());
                    if (npcTransform != null && playerTransform != null
                            && approaching(role.getBodySteering(), npcTransform.getPosition(), playerTransform.getPosition()))
                        intent = Intent.TOWARDS_PLAYER;
                }
                if (motion instanceof BodyMotionMoveAway
                        && sameEntity(target == null ? lockedTarget : target, player)) intent = Intent.AWAY_FROM_PLAYER;
                Capability capability = motion instanceof BodyMotionCharge ? Capability.ATTACK_CAPABLE : tree.capability;
                return new Signals(capability, intent, activeAttackPlayer, motion.getClass().getSimpleName());
            } catch (RuntimeException | LinkageError ignored) {
                return new Signals(tree.capability, Intent.OTHER, activeAttackPlayer, "unavailable");
            }
        }

        /**
         * A charge counts as an attack while it is lining up, winding up or running at the
         * player; one that has finished, lost its target or been blocked does not (the NPC then
         * falls back to its other signals). Matched by name: 0.7.0 adds InStopRange, so the
         * enum's ordinals differ between server versions. Unknown states keep the old behaviour.
         */
        static boolean chargeEngaged(BodyMotionCharge charge) {
            Enum<?> state = charge.getState();
            if (state == null) return true;
            return switch (state.name()) {
                case "Finished", "LostTarget", "Obstructed", "Knockback" -> false;
                default -> true;
            };
        }

        /** True when the steering points towards the player (within about 87 degrees of straight at them). */
        static boolean approaching(Steering steering, Vector3dc npc, Vector3dc player) {
            if (steering == null || !steering.hasTranslation()) return false;
            double dx = player.x() - npc.x(), dz = player.z() - npc.z();
            double sx = steering.getX(), sz = steering.getZ();
            double product = (dx * dx + dz * dz) * (sx * sx + sz * sz);
            return product > 1e-12 && dx * sx + dz * sz > 0.05 * Math.sqrt(product);
        }

        /**
         * Role indexes whose behaviour tree has no offensive node, with the classifier generation
         * they were read in. Every NPC instance builds its own Role, so without this each newly
         * spawned passive creature had its whole tree walked (up to 8192 nodes) on the world
         * thread. Only NO_OFFENSE is shared: attack-capable roles still walk, since they need
         * their own instance's attack actions.
         */
        private static final ConcurrentHashMap<Integer, Long> PASSIVE_ROLES = new ConcurrentHashMap<>();

        /** The creature's inspected behaviour tree, walked once per role instance and then remembered. */
        private static Tree tree(Role role, int roleIndex) {
            Instruction root = role.getRootInstruction();
            Tree cached = TREES.get(role);
            if (cached != null && cached.root.get() == root) return cached;
            long generation = NpcThreatClassifier.GENERATION.get();
            Long passive = roleIndex < 0 ? null : PASSIVE_ROLES.get(roleIndex);
            Tree tree;
            if (passive != null && passive == generation) {
                tree = new Tree(new WeakReference<>(root), Capability.NO_OFFENSE, List.of());
            } else {
                List<WeakReference<ActionAttack>> attacks = new ArrayList<>();
                Capability capability = inspect(root, attacks);
                tree = new Tree(new WeakReference<>(root), capability, List.copyOf(attacks));
                if (roleIndex >= 0) {
                    if (capability == Capability.NO_OFFENSE) {
                        DapperMapUtil.putBounded(PASSIVE_ROLES, roleIndex, generation, 4096);
                    } else PASSIVE_ROLES.remove(roleIndex);
                }
            }
            TREES.put(role, tree);
            return tree;
        }

        /**
         * Walks a behaviour tree, collecting its attack actions. The answer is "can attack" when any
         * part can, "unknown" when some part couldn't be read or recognised, and "no offence" only
         * when every part was recognised as harmless.
         */
        static Capability inspect(IAnnotatedComponent root, List<WeakReference<ActionAttack>> attacks) {
            if (root == null) return Capability.UNKNOWN;
            Set<IAnnotatedComponent> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            ArrayDeque<IAnnotatedComponent> remaining = new ArrayDeque<>();
            remaining.add(root);
            boolean offensive = false, incomplete = false;
            while (!remaining.isEmpty() && seen.size() < 8192) {
                IAnnotatedComponent node = remaining.removeFirst();
                if (!seen.add(node)) continue;
                Capability kind = componentCapability(node.getClass());
                offensive |= kind == Capability.ATTACK_CAPABLE;
                incomplete |= kind == Capability.UNKNOWN;
                if (node instanceof ActionAttack attack) attacks.add(new WeakReference<>(attack));
                try {
                    if (node instanceof Instruction instruction) {
                        if (CHILDREN == null || ACTIONS == null) { incomplete = true; continue; }
                        for (Instruction child : (Instruction[]) CHILDREN.get(instruction)) enqueue(remaining, child);
                        ActionList actions = (ActionList) ACTIONS.get(instruction);
                        for (int i = 0; i < actions.actionCount(); i++) enqueue(remaining, actions.getComponent(i));
                        enqueue(remaining, instruction.getSensor());
                        enqueue(remaining, instruction.getBodyMotion());
                        enqueue(remaining, instruction.getHeadMotion());
                    } else if (node instanceof IAnnotatedComponentCollection collection) {
                        int count = collection.componentCount();
                        if (count < 0 || count > 8192) { incomplete = true; continue; }
                        for (int i = 0; i < count; i++) enqueue(remaining, collection.getComponent(i));
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                    incomplete = true;
                }
            }
            incomplete |= !remaining.isEmpty();
            return offensive ? Capability.ATTACK_CAPABLE : incomplete ? Capability.UNKNOWN : Capability.NO_OFFENSE;
        }

        /** Judges one behaviour-tree part by its class. Anything not from Hytale is UNKNOWN. */
        static Capability componentCapability(Class<?> type) {
            if (ActionAttack.class.isAssignableFrom(type) || BodyMotionCharge.class.isAssignableFrom(type))
                return Capability.ATTACK_CAPABLE;
            String name = type.getName();
            if (!name.startsWith("com.hypixel.hytale.server.npc.")) return Capability.UNKNOWN;
            // These can damage, change roles, or create combat through another interaction.
            // Their absence cannot be treated as a proof that an unfamiliar system is safe.
            if (Action.class.isAssignableFrom(type)) {
                String simple = type.getSimpleName();
                if (simple.equals("ActionEntityHitInteraction") || simple.equals("ActionBlockHitInteraction"))
                    return Capability.ATTACK_CAPABLE;
                if (simple.equals("ActionSpawnInteraction") || simple.equals("ActionApplyEntityEffect")
                        || simple.equals("ActionSetStat") || simple.equals("ActionSetHealthRegen")
                        || simple.equals("ActionRole") || simple.equals("ActionSpawn")
                        || simple.equals("ActionTriggerSpawners")) return Capability.UNKNOWN;
                if (name.contains(".corecomponents.combat.")) return Capability.UNKNOWN;
            }
            return Capability.NO_OFFENSE;
        }

        /** The target found by the nearest enclosing instruction's sensor, or null. */
        private static Ref<EntityStore> targetFromParents(IAnnotatedComponent node) {
            // The fixed bound also terminates malformed cyclic parent chains.
            // No per-query visited-set allocation is needed for this read-only walk.
            for (int i = 0; node != null && i < 64; i++, node = node.getParent()) {
                if (node instanceof Instruction instruction) {
                    var sensor = instruction.getSensor();
                    var info = sensor == null ? null : sensor.getSensorInfo();
                    var position = info == null ? null : info.getPositionProvider();
                    Ref<EntityStore> target = position == null ? null : position.getTarget();
                    if (target != null && target.isValid()) return target;
                }
            }
            return null;
        }

        /** A private field of Hytale's Instruction class, or null when it no longer exists. */
        private static Field instructionField(String name) {
            try {
                Field field = Instruction.class.getDeclaredField(name);
                return field.trySetAccessible() ? field : null;
            } catch (ReflectiveOperationException | RuntimeException ignored) { return null; }
        }
        private static void enqueue(ArrayDeque<IAnnotatedComponent> queue, IAnnotatedComponent node) {
            if (queue.size() >= 8192) throw new IllegalStateException("NPC inspection budget exceeded");
            if (node != null) queue.addLast(node);
        }
    }

    /** Cached, read-only inspection of loaded role assets. No AI or attitude is modified. */
    static final class NpcThreatClassifier {
        private record Cached(BuilderInfo info, long generation, NpcThreatProfile profile) { }
        private static final ConcurrentHashMap<Integer, Cached> CACHE = new ConcurrentHashMap<>();
        private static final AtomicLong GENERATION = new AtomicLong();
        /** Role indexes whose profile is being read on the render pool. */
        private static final Set<Integer> PENDING = ConcurrentHashMap.newKeySet();
        private static volatile BuilderManager observedManager;

        private NpcThreatClassifier() { }

        /**
         * What a role's asset files say about its behaviour. The files are read on the render pool,
         * so until they arrive this returns the role's previous profile, or LOADING. World thread.
         */
        static NpcThreatProfile profileFor(int roleIndex) {
            try {
                NPCPlugin plugin = NPCPlugin.get();
                if (plugin == null) return NpcThreatProfile.UNKNOWN;
                BuilderManager manager = plugin.getBuilderManager();
                if (manager != observedManager) observe(manager);
                BuilderInfo info = plugin.getRoleBuilderInfo(roleIndex);
                if (info == null) return NpcThreatProfile.UNKNOWN;
                long generation = GENERATION.get();
                Cached cached = CACHE.get(roleIndex);
                if (cached != null && cached.info == info && cached.generation == generation) return cached.profile;
                // Reading and parsing the role's JSON assets is file I/O: do it on the render
                // pool, never on the world thread. Until it lands, use the previous profile for
                // this role (after an asset reload) or UNKNOWN, which classifies conservatively
                // from live attitude/AI state. The threat cache re-checks within 750 ms.
                if (PENDING.add(roleIndex) && !DynamicMinimapSession.renderAsync(() -> {
                    try {
                        // Components can be referenced repeatedly by one resolved role. Read
                        // each asset once per resolution, including missing/unreadable assets.
                        var assets = new HashMap<String, JsonObject>();
                        NpcThreatProfile profile = NpcThreatProfile.resolve(info.getKeyName(), name -> {
                            if (!assets.containsKey(name)) assets.put(name, read(manager, name));
                            return assets.get(name);
                        });
                        // Drop the result if assets were reloaded while it was being read.
                        if (GENERATION.get() == generation) CACHE.put(roleIndex, new Cached(info, generation, profile));
                    } catch (RuntimeException | LinkageError ignored) {
                        // Stays UNKNOWN; retried on a later scan.
                    } finally {
                        PENDING.remove(roleIndex);
                    }
                })) PENDING.remove(roleIndex); // Render pool busy: retry on a later scan.
                // LOADING classifies exactly like UNKNOWN; it also tells the threat cache to re-check soon.
                return cached != null ? cached.profile : NpcThreatProfile.LOADING;
            } catch (RuntimeException | LinkageError failure) {
                return NpcThreatProfile.UNKNOWN;
            }
        }

        /**
         * Starts listening for role reloads, which drop every cached profile. Hytale has no way to
         * remove this listener, so each /plugin reload leaves one behind.
         */
        private static synchronized void observe(BuilderManager manager) {
            if (manager == observedManager) return;
            manager.addBuilderReloadListener(ignored -> {
                GENERATION.incrementAndGet();
                CACHE.clear();
            });
            GENERATION.incrementAndGet();
            CACHE.clear();
            // Publish only after listener registration and invalidation are complete.
            observedManager = manager;
        }

        /** A role's asset file as JSON, or null when missing or unreadable. Render pool only (disk). */
        private static JsonObject read(BuilderManager manager, String name) {
            BuilderInfo info = manager.tryGetBuilderInfo(manager.getIndex(name));
            if (info == null || info.getPath() == null) return null;
            try (Reader reader = Files.newBufferedReader(info.getPath(), StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            } catch (IOException | RuntimeException ignored) {
                return null;
            }
        }

        /**
         * Decides the threat colour. Order matters; the first rule that fits wins: 1. attacking this
         * player now (live evidence, whatever the species); 2. friendly; 3. can't attack, or only
         * ever flees; 4. an aggressive species, even while calm; 5. hostile or neutral by its
         * attitude towards the player. When unsure it answers neutral, so a harmless creature isn't
         * shown as a threat.
         */
        static DynamicMinimapColours.Key classify(NpcThreatProfile profile, Attitude attitude,
                                                  Attitude defaultAttitude, Attitude override, boolean targetingPlayer,
                                                  String state, boolean executingAttack, NpcBehaviourSignals.Signals signals) {
            var capability = signals.capability();
            boolean towards = signals.intent() == NpcBehaviourSignals.Intent.TOWARDS_PLAYER
                    || signals.intent() == NpcBehaviourSignals.Intent.CHARGE_PLAYER;
            boolean potentiallyHostile = !friendly(attitude) && !friendly(override)
                    && (attitude == Attitude.HOSTILE || defaultAttitude == Attitude.HOSTILE
                    || override == Attitude.HOSTILE || profile.kind() == NpcThreatProfile.Kind.AGGRESSIVE);
            // An activated attack action and its sensor target override assumptions about
            // species, templates, state names and the default target slot.
            if (signals.activeAttackTargetPlayer()) return HOSTILE_ACTIVE;
            boolean defensive = profile.kind() == NpcThreatProfile.Kind.DEFENSIVE || profile.kind() == NpcThreatProfile.Kind.EVASIVE;
            if (towards && capability == NpcBehaviourSignals.Capability.ATTACK_CAPABLE && potentiallyHostile
                    && (!defensive || override == Attitude.HOSTILE || profile.offensiveState(state)
                    || signals.intent() == NpcBehaviourSignals.Intent.CHARGE_PLAYER))
                return HOSTILE_ACTIVE;

            // Active engagement includes chasing and combat back-off, not just a strike frame.
            // Unknown roles require both hostility and actual attack execution.
            boolean executionFallback = (!profile.combatStates() || state == null)
                    && executingAttack && attitude == Attitude.HOSTILE;
            if (targetingPlayer && !profile.disengagingState(state)
                    && (profile.offensiveState(state) && capability != NpcBehaviourSignals.Capability.NO_OFFENSE
                    || executionFallback))
                return HOSTILE_ACTIVE;
            if (friendly(attitude) || friendly(override)) return FRIENDLY;
            if (capability == NpcBehaviourSignals.Capability.NO_OFFENSE) return NEUTRAL;
            if (profile.kind() == NpcThreatProfile.Kind.FLEE_ONLY
                    && capability != NpcBehaviourSignals.Capability.ATTACK_CAPABLE) return NEUTRAL;
            // A known dangerous predator does not become safe just because its attention
            // or temporary attitude is Neutral before detection.
            if (profile.kind() == NpcThreatProfile.Kind.AGGRESSIVE) return HOSTILE;
            if (signals.intent() == NpcBehaviourSignals.Intent.AWAY_FROM_PLAYER) return NEUTRAL;
            if (override == Attitude.HOSTILE) return HOSTILE;
            if (profile.kind() == NpcThreatProfile.Kind.DEFENSIVE || profile.kind() == NpcThreatProfile.Kind.EVASIVE) return NEUTRAL;
            if ((profile.kind() == NpcThreatProfile.Kind.STANDARD
                    || capability == NpcBehaviourSignals.Capability.ATTACK_CAPABLE) && defaultAttitude == Attitude.HOSTILE)
                return HOSTILE;
            return attitude == Attitude.HOSTILE ? HOSTILE : NEUTRAL;
        }

        private static boolean friendly(Attitude attitude) {
            return attitude == Attitude.FRIENDLY || attitude == Attitude.REVERED;
        }
    }

    /**
     * How a creature role behaves, worked out from Hytale's own role templates plus the states and
     * actions in its asset files. Reads current asset definitions, never species names or predator
     * group membership. This is deliberately not a general Hytale expression interpreter.
     *
     * {@code critter}: Critter Markers bits for a creature that can only flee (never attack):
     * {@link #GROUND_CRITTER} for Hytale's "Critter" memory category (mice, frogs, squirrels,
     * snails...), {@link #FLYING_CRITTER} for one that moves by flying (birds, bats). 0 otherwise.
     */
    static record NpcThreatProfile(Kind kind, boolean combatStates, Set<String> offensiveRoots, int critter) {
        static final int GROUND_CRITTER = DynamicMinimapSetting.CRITTERS_HIDE_GROUND;
        static final int FLYING_CRITTER = DynamicMinimapSetting.CRITTERS_HIDE_FLYING;
        NpcThreatProfile(Kind kind, boolean combatStates) {
            this(kind, combatStates, combatStates ? Set.of("Combat", "Flee.Attack") : Set.of());
        }
        NpcThreatProfile(Kind kind, boolean combatStates, Set<String> offensiveRoots) {
            this(kind, combatStates, offensiveRoots, 0);
        }
        enum Kind { UNKNOWN, FLEE_ONLY, EVASIVE, AGGRESSIVE, DEFENSIVE, STANDARD }
        static final NpcThreatProfile UNKNOWN = new NpcThreatProfile(Kind.UNKNOWN, false);
        /** Same as UNKNOWN, returned (by identity) while the role's profile is still being read. */
        static final NpcThreatProfile LOADING = new NpcThreatProfile(Kind.UNKNOWN, false);

        /**
         * Works out a role's behaviour from its asset files. A role is often a "Variant" of a
         * template: this follows the chain to the template, applies each variant's changes on top,
         * then picks the known behaviour for that template or, for an unknown one, infers it from
         * the instructions. {@code assets}: role name to its JSON.
         */
        static NpcThreatProfile resolve(String roleName, Function<String, JsonObject> assets) {
            List<JsonObject> variants = new ArrayList<>();
            Set<String> visited = new HashSet<>();
            String name = roleName;
            JsonObject root = null;
            while (name != null && visited.add(name) && visited.size() <= 64) {
                JsonObject json = assets.apply(name);
                if (json == null) return UNKNOWN;
                if (!"Variant".equals(jsonString(json.get("Type")))) {
                    root = json;
                    break;
                }
                variants.add(json);
                name = jsonString(json.get("Reference"));
            }
            if (root == null) return UNKNOWN;
            // Replacing instructions invalidates our knowledge of the template's behaviour.
            for (JsonObject variant : variants) {
                JsonObject modify = jsonObject(variant.get("Modify"));
                if (modify != null && (modify.has("Instructions") || modify.has("StateTransitions")
                        || modify.has("StartState"))) return UNKNOWN;
            }
            Map<String, JsonElement> parameters = new HashMap<>();
            collectParameters(root, parameters);
            for (int i = variants.size() - 1; i >= 0; i--) collectParameters(variants.get(i), parameters);
            Map<String, JsonElement> values = new HashMap<>();
            root.entrySet().forEach(entry -> values.put(entry.getKey(), entry.getValue()));
            for (int i = variants.size() - 1; i >= 0; i--) {
                JsonObject modify = jsonObject(variants.get(i).get("Modify"));
                if (modify != null) modify.entrySet().forEach(entry -> values.put(entry.getKey(), entry.getValue()));
            }
            return switch (name) {
                case "Template_Beasts_Passive_Critter", "Template_Birds_Passive",
                     "Template_Swimming_Passive", "Template_Edible_Critter" ->
                        new NpcThreatProfile(Kind.FLEE_ONLY, false, Set.of(), critterBits(values, parameters));
                case "Template_Predator" -> {
                    // Most predator variants (zombies, ghoul, werewolf, raptor, ...) don't set the
                    // flag themselves: fall back to the template's parameter default (false in 0.7.1).
                    Boolean flee = fleeIfNotThreatened(values, parameters);
                    yield flee == null ? UNKNOWN : new NpcThreatProfile(flee ? Kind.DEFENSIVE : Kind.AGGRESSIVE, true);
                }
                case "Template_Intelligent", "Template_Flying_Aggressive", "Template_Swimming_Aggressive",
                     "Template_Animal_Neutral", "Template_Livestock" ->
                        new NpcThreatProfile(Kind.STANDARD, true);
                default -> inferStructure(values, parameters, assets);
            };
        }

        /**
         * Critter Markers bits for a creature with no attacks (flee-only or evasive): ground when
         * its memory category is "Critter", flying when it has a Fly motion controller. Read from
         * the same resolved role values as the threat profile, so it costs no extra asset reads.
         */
        private static int critterBits(Map<String, JsonElement> values, Map<String, JsonElement> parameters) {
            int bits = 0;
            try {
                JsonElement controllers = values.get("MotionControllerList");
                if (controllers != null && controllers.isJsonArray()) {
                    for (JsonElement controller : controllers.getAsJsonArray()) {
                        JsonObject object = jsonObject(controller);
                        if (object != null && "Fly".equals(jsonString(object.get("Type")))) bits |= FLYING_CRITTER;
                    }
                }
                // Flyers count as flying only, so Hide Ground never hides a bird.
                if (bits == 0 && "Critter".equals(jsonString(evaluate(values.get("MemoriesCategory"), parameters, new HashSet<>()))))
                    bits |= GROUND_CRITTER;
            } catch (RuntimeException ignored) { }
            return bits;
        }

        /** States that never count as offensive, even when an attack is nested inside them. */
        private static final Set<String> PASSIVE_STATES =
                Set.of("Idle", "Alerted", "Flee", "Panic", "Sleep", "ReturnHome", "Search");

        /**
         * True when a state name is one of this role's attack states or nested below one ("Combat"
         * also covers "Combat.Chase").
         */
        boolean offensiveState(String state) {
            if (!combatStates || state == null) return false;
            // Combat.Maybe decides whether to accept a flock request; it is not engagement yet.
            if (state.equals("Combat.Maybe")) return false;
            // Plain loop: no stream or string concatenation on this per-classification path.
            for (String root : offensiveRoots) {
                if (state.startsWith(root) && (state.length() == root.length()
                        || state.charAt(root.length()) == '.')) return true;
            }
            return false;
        }

        /** Recognise the actual state/action contract in renamed or independently built
         * templates. A parameter name alone never establishes predator disposition. */
        private static NpcThreatProfile inferStructure(Map<String, JsonElement> values, Map<String, JsonElement> parameters, Function<String, JsonObject> assets) {
            JsonElement instructions = values.get("Instructions");
            Set<String> offensive = new HashSet<>();
            collectOffensiveStates(instructions, "", offensive, 0);
            if (offensive.isEmpty()) return NpcAssetEvasion.avoidsPlayer(instructions, parameters, values, assets)
                    ? new NpcThreatProfile(Kind.EVASIVE, false, Set.of(), critterBits(values, parameters)) : UNKNOWN;
            Kind kind = Kind.STANDARD;
            // This explicit decision governs whether a detected player is fled from or
            // passed to combat. It excludes owner-follow/taming trees with different rules.
            JsonElement disposition = evaluate(values.get("DefaultPlayerAttitude"), parameters, new HashSet<>());
            String dispositionName = jsonString(disposition);
            if (!"Friendly".equals(dispositionName) && !"Revered".equals(dispositionName)
                    && offensive.contains("Combat") && playerFleeDecision(instructions, 0)
                    && hasChaseDecision(instructions, 0)) {
                Boolean flee = fleeIfNotThreatened(values, parameters);
                if (flee != null) kind = flee ? Kind.DEFENSIVE : Kind.AGGRESSIVE;
            }
            return new NpcThreatProfile(kind, true, Set.copyOf(offensive));
        }

        /**
         * Collects the names of states that contain an attack. {@code enclosing} is the state the
         * current node sits in, as a nested state is written relative to it (".Chase").
         */
        private static void collectOffensiveStates(JsonElement element, String enclosing, Set<String> result, int depth) {
            if (element == null || depth > 64) return;
            if (element.isJsonArray()) {
                for (JsonElement child : element.getAsJsonArray()) collectOffensiveStates(child, enclosing, result, depth + 1);
            } else if (element.isJsonObject()) {
                JsonObject node = element.getAsJsonObject();
                if (jsonDisabled(node)) return;
                JsonObject sensor = jsonObject(node.get("Sensor"));
                String state = sensor != null && "State".equals(jsonString(sensor.get("Type"))) ? jsonString(sensor.get("State")) : null;
                String current = state == null ? enclosing : state.startsWith(".") ? enclosing + state : state;
                if (state != null && !current.isEmpty()
                        && ((!PASSIVE_STATES.contains(current)
                        && hasType(node.get("Instructions"), "Attack", depth + 1))
                        || hasType(node.get("Actions"), "Attack", depth + 1)))
                    result.add(current);
                collectOffensiveStates(node.get("Instructions"), current, result, depth + 1);
            }
        }

        // Role-tree searches (depth-limited to 64, through DapperMapUtil.jsonAny). The decision
        // searches and hasType skip disabled nodes; the group and state-action searches don't.

        /** An enabled "FleeIfNotThreatened" branch whose sensor includes players and whose actions enter Flee. */
        private static boolean playerFleeDecision(JsonElement element, int depth) {
            return jsonAny(element, depth, 64, true, (node, nodeDepth) -> {
                JsonObject enabled = jsonObject(node.get("Enabled"));
                return enabled != null && "FleeIfNotThreatened".equals(jsonString(enabled.get("Compute")))
                        && hasPlayerGroup(node.get("Sensor"), nodeDepth + 1) && hasStateAction(node.get("Actions"), "Flee", nodeDepth + 1);
            });
        }

        /** A "!FleeIfNotThreatened" branch with a Target sensor whose actions send Combat.Message. */
        private static boolean hasChaseDecision(JsonElement element, int depth) {
            return jsonAny(element, depth, 64, true, (node, nodeDepth) -> {
                JsonObject enabled = jsonObject(node.get("Enabled"));
                return enabled != null && "!FleeIfNotThreatened".equals(jsonString(enabled.get("Compute")))
                        && hasType(node.get("Sensor"), "Target", nodeDepth + 1)
                        && hasStateAction(node.get("Actions"), "Combat.Message", nodeDepth + 1);
            });
        }

        /** An NPCGroup node whose IncludeGroups lists "Player". */
        private static boolean hasPlayerGroup(JsonElement element, int depth) {
            return jsonAny(element, depth, 64, false, (node, nodeDepth) -> {
                if (!"NPCGroup".equals(jsonString(node.get("Type"))) || !node.has("IncludeGroups")
                        || !node.get("IncludeGroups").isJsonArray()) return false;
                for (JsonElement group : node.getAsJsonArray("IncludeGroups")) if ("Player".equals(jsonString(group))) return true;
                return false;
            });
        }

        /** A State action that enters {@code state}. */
        private static boolean hasStateAction(JsonElement element, String state, int depth) {
            return jsonAny(element, depth, 64, false, (node, nodeDepth) ->
                    "State".equals(jsonString(node.get("Type"))) && state.equals(jsonString(node.get("State"))));
        }

        /** An enabled node of the given "Type". */
        private static boolean hasType(JsonElement element, String type, int depth) {
            return jsonAny(element, depth, 64, true, (node, nodeDepth) -> type.equals(jsonString(node.get("Type"))));
        }

        /** True while the creature is breaking off (fleeing, panicking, returning home). */
        boolean disengagingState(String state) {
            if (!combatStates || state == null || state.equals("Flee.Attack")) return false;
            return state.equals("Flee") || state.startsWith("Flee.")
                    || state.equals("Panic") || state.startsWith("Panic.")
                    || state.equals("ReturnHome") || state.startsWith("ReturnHome.")
                    || state.equals("Combat.Maybe");
        }

        /**
         * The role's resolved FleeIfNotThreatened flag (its own value, else the template's parameter
         * default), or null when it isn't a plain boolean.
         */
        private static Boolean fleeIfNotThreatened(Map<String, JsonElement> values, Map<String, JsonElement> parameters) {
            JsonElement raw = values.get("FleeIfNotThreatened");
            if (raw == null) raw = parameters.get("FleeIfNotThreatened");
            return DapperMapUtil.jsonBool(evaluate(raw, parameters, new HashSet<>()));
        }

        /** Adds a file's parameter defaults to {@code result}, replacing earlier ones of the same name. */
        private static void collectParameters(JsonObject json, Map<String, JsonElement> result) {
            JsonObject parameters = jsonObject(json.get("Parameters"));
            if (parameters == null) return;
            parameters.entrySet().forEach(entry -> {
                JsonObject definition = jsonObject(entry.getValue());
                if (definition != null && definition.has("Value")) result.put(entry.getKey(), definition.get("Value"));
            });
        }

        /**
         * The plain value behind {"Compute": "ParameterName"}, following names until a value is
         * found. Null for real expressions, which aren't interpreted, and for names that lead back
         * to themselves.
         */
        private static JsonElement evaluate(JsonElement value, Map<String, JsonElement> parameters, Set<String> seen) {
            if (value == null || value.isJsonNull()) return null;
            if (value.isJsonPrimitive()) return value;
            JsonObject expression = jsonObject(value);
            String parameter = expression == null ? null : jsonString(expression.get("Compute"));
            if (parameter == null || !PARAMETER_NAME.matcher(parameter).matches() || !seen.add(parameter)) return null;
            return evaluate(parameters.get(parameter), parameters, seen);
        }

    }

    /** Positive avoidance policy from resolved instruction components, not a proof that
     * arbitrary external mod code cannot damage. Unknown references fail conservatively. */
    static final class NpcAssetEvasion {
        /** Keys whose replacement would change what a referenced component does. */
        private static final List<String> EXECUTABLE_KEYS =
                List.of("Instructions", "Actions", "Action", "Sensor", "Sensors", "BodyMotion", "HeadMotion", "Content");
        /** Native offensive component types; any of them rules out an "avoids player" profile. */
        private static final List<String> OFFENSIVE_TYPES =
                List.of("Attack", "Charge", "EntityHitInteraction", "BlockHitInteraction", "SpawnInteraction", "ApplyEntityEffect");
        /**
         * True only when the role clearly runs from players: it notices them, that leads to its Flee
         * state, that state really moves it away, and nothing in the tree can attack.
         */
        static boolean avoidsPlayer(JsonElement instructions, Map<String, JsonElement> parameters,
                                    Map<String, JsonElement> values, Function<String, JsonObject> assets) {
            Map<String, JsonElement> environment = new HashMap<>(parameters);
            values.forEach((key, value) -> environment.put(key, resolve(value, parameters)));
            try {
                int[] budget = {32768};
                JsonElement tree = expand(instructions, environment, Map.of(), assets, 0, budget);
                // Never suppress a native attack/hit/charge route, including one hidden
                // behind a component reference. It needs an offensive profile instead.
                for (String offense : OFFENSIVE_TYPES)
                    if (containsType(tree, offense)) return false;
                return playerAlert(tree) && stateBranch(tree, "Alerted", "Flee", false)
                        && stateBranch(tree, "Flee", "Flee", true);
            } catch (RuntimeException failure) { return false; }
        }

        /**
         * Copies a role's instructions with every reference to a shared component replaced by that
         * component's content, so the checks above can search one complete tree. {@code states} maps
         * a component's own state names to the ones the role gave it. {@code budget} is the number
         * of nodes left, which stops huge or endless trees. Throws when anything can't be resolved:
         * the role then counts as "not known to avoid players".
         */
        private static JsonElement expand(JsonElement element, Map<String, JsonElement> parameters, Map<String, String> states,
                                          Function<String, JsonObject> assets, int depth, int[] budget) {
            if (element == null) return JsonNull.INSTANCE;
            if (depth > 64 || --budget[0] < 0) throw new IllegalArgumentException("inspection budget");
            if (element.isJsonArray()) {
                JsonArray out = new JsonArray();
                for (JsonElement child : element.getAsJsonArray()) out.add(expand(child, parameters, states, assets, depth + 1, budget));
                return out;
            }
            if (!element.isJsonObject()) return element.deepCopy();
            JsonObject node = element.getAsJsonObject();
            if (node.has("Enabled") && new JsonPrimitive(false).equals(resolve(node.get("Enabled"), parameters))) return JsonNull.INSTANCE;
            if (node.has("Reference")) {
                for (String key : EXECUTABLE_KEYS)
                    if (node.has(key)) throw new IllegalArgumentException("executable reference override");
                JsonElement reference = resolve(node.get("Reference"), parameters);
                if (!reference.isJsonPrimitive() || !reference.getAsJsonPrimitive().isString())
                    throw new IllegalArgumentException("unresolved component reference");
                String name = reference.getAsString();
                if (name.isEmpty() && node.has("Nullable") && node.get("Nullable").getAsBoolean()) return JsonNull.INSTANCE;
                JsonObject definition = assets.apply(name);
                if (definition == null || !definition.has("Content")) throw new IllegalArgumentException("missing component");
                Map<String, JsonElement> childEnv = new HashMap<>(parameters);
                JsonObject params = jsonObject(definition.get("Parameters"));
                if (params != null) params.entrySet().forEach(entry -> {
                    JsonObject parameter = jsonObject(entry.getValue());
                    if (parameter != null && parameter.has("Value")) childEnv.put(entry.getKey(), resolve(parameter.get("Value"), parameters));
                });
                JsonObject modify = jsonObject(node.get("Modify"));
                if (modify != null) for (String key : EXECUTABLE_KEYS)
                    if (modify.has(key)) throw new IllegalArgumentException("executable component replacement");
                if (modify != null) modify.entrySet().forEach(entry -> childEnv.put(entry.getKey(), resolve(entry.getValue(), parameters)));
                Map<String, String> childStates = new HashMap<>();
                JsonElement imports = params == null ? null : params.get("_ImportStates");
                JsonElement exports = childEnv.get("_ExportStates");
                if (imports != null && imports.isJsonArray()) {
                    if (exports == null || !exports.isJsonArray() || imports.getAsJsonArray().size() != exports.getAsJsonArray().size())
                        throw new IllegalArgumentException("unresolved state exports");
                    for (int i = 0; i < imports.getAsJsonArray().size(); i++) {
                        String imported = imports.getAsJsonArray().get(i).getAsString();
                        String exported = exports.getAsJsonArray().get(i).getAsString();
                        childStates.put(imported, states.getOrDefault(exported, exported));
                    }
                }
                return expand(definition.get("Content"), childEnv, childStates, assets, depth + 1, budget);
            }
            JsonObject out = new JsonObject();
            for (var entry : node.entrySet()) {
                if (entry.getKey().equals("$Comment") || entry.getKey().equals("Parameters")) continue;
                out.add(entry.getKey(), expand(resolve(entry.getValue(), parameters), parameters, states, assets, depth + 1, budget));
            }
            if ("ParentState".equals(jsonString(out.get("Type")))) {
                String state = jsonString(out.get("State"));
                if (state == null || !states.containsKey(state)) throw new IllegalArgumentException("unresolved parent state");
                out.addProperty("Type", "State");
                out.addProperty("State", states.get(state));
            }
            return out;
        }

        /** Like evaluate, but keeps the last value it reached instead of giving up. */
        private static JsonElement resolve(JsonElement value, Map<String, JsonElement> parameters) {
            Set<String> seen = new HashSet<>();
            while (value != null && value.isJsonObject()) {
                String key = jsonString(value.getAsJsonObject().get("Compute"));
                if (key == null || !PARAMETER_NAME.matcher(key).matches() || !seen.add(key) || !parameters.containsKey(key)) break;
                value = parameters.get(key);
            }
            return value == null ? JsonNull.INSTANCE : value;
        }
        /** A branch that senses a player and enters Alerted. */
        private static boolean playerAlert(JsonElement tree) {
            return any(tree, node -> positivePlayer(node.get("Sensor")) && containsStateAction(node.get("Actions"), "Alerted"));
        }
        /**
         * A branch for {@code state} that leads to {@code goal}: a movement of that type when {@code
         * motion} is set, else a change to that state.
         */
        private static boolean stateBranch(JsonElement tree, String state, String goal, boolean motion) {
            return any(tree, node -> {
                JsonObject sensor = jsonObject(node.get("Sensor"));
                if (sensor == null || !"State".equals(jsonString(sensor.get("Type"))) || !state.equals(jsonString(sensor.get("State")))) return false;
                return motion ? containsType(node.get("Instructions"), goal)
                        : containsStateAction(node.get("Actions"), goal)
                        || any(node.get("Instructions"), child -> containsStateAction(child.get("Actions"), goal));
            });
        }
        /** A sensor that looks for players, ignoring anything inside a "Not". */
        private static boolean positivePlayer(JsonElement element) {
            if (element == null) return false;
            if (element.isJsonArray()) {
                for (JsonElement child : element.getAsJsonArray()) if (positivePlayer(child)) return true;
            } else if (element.isJsonObject()) {
                JsonObject node = element.getAsJsonObject();
                if ("Not".equals(jsonString(node.get("Type")))) return false;
                if ("Player".equals(jsonString(node.get("Type")))) return true;
                for (var entry : node.entrySet()) if (positivePlayer(entry.getValue())) return true;
            }
            return false;
        }
        private static boolean containsStateAction(JsonElement tree, String state) {
            return any(tree, node -> "State".equals(jsonString(node.get("Type"))) && state.equals(jsonString(node.get("State"))));
        }
        private static boolean containsType(JsonElement tree, String type) {
            return any(tree, node -> type.equals(jsonString(node.get("Type"))));
        }
        /** Any node in an expanded tree (already bounded by expand's budget, so no depth limit). */
        private static boolean any(JsonElement element, Predicate<JsonObject> predicate) {
            return jsonAny(element, 0, Integer.MAX_VALUE, false, (node, nodeDepth) -> predicate.test(node));
        }
    }
}
