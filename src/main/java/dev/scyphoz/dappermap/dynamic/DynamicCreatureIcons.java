package dev.scyphoz.dappermap.dynamic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hypixel.hytale.component.ComponentAccessor;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.protocol.Cosmetic;
import com.hypixel.hytale.protocol.ItemArmorSlot;
import com.hypixel.hytale.server.core.asset.type.item.config.Item;
import com.hypixel.hytale.server.core.asset.type.model.config.Model;
import com.hypixel.hytale.server.core.asset.type.model.config.ModelAsset;
import com.hypixel.hytale.server.core.asset.type.model.config.ModelAttachment;
import com.hypixel.hytale.server.core.cosmetics.CosmeticRegistry;
import com.hypixel.hytale.server.core.cosmetics.CosmeticsModule;
import com.hypixel.hytale.server.core.cosmetics.PlayerSkinPart;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerSettings;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerSkinComponent;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import dev.scyphoz.dappermap.util.DapperMapUtil;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonBool;
import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonNumber;
import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonObject;
import static dev.scyphoz.dappermap.util.DapperMapUtil.jsonString;

/**
 * Creature face icons for the optional "Icons" creature-marker style.
 *
 * <p>Each creature type gets one outlined face icon, built once on the render pool and shared
 * by every player; its outer edge takes the creature's threat colour (one variant per colour
 * actually seen). The image comes from, in order:
 * <ol>
 *   <li>a front-on render of the creature model's {@code Head} (or {@code Skull}) node and
 *       its children, plus any head attachments the NPC wears (eyes, hair, hats). Works for
 *       any creature with a model, including those added by mod packs;</li>
 *   <li>a head crop of Hytale's generated portrait ({@code Icons/ModelsGenerated/...}) or
 *       the model's own {@code Icon};</li>
 *   <li>a badge showing the creature's initials.</li>
 * </ol>
 * The world thread only derives a short key per creature (cached per entity until its model
 * changes); all asset loading and drawing happens on the render pool.
 *
 * <p>Other players get head icons through the same pipeline (see {@link PlayerKeyCache}). The
 * server's player Model is only the bare "Player" asset, so the head is rebuilt from the
 * player's skin (cosmetic part ids, greyscale textures tinted by gradient sets) plus, when
 * wanted, the helmet they wear. Player icons use their own path prefix ({@code player-}).
 */
public final class DynamicCreatureIcons {
    /** Logical HUD size of a creature icon on a 220 px map (scaled with map size). */
    public static final int MARKER_SIZE = 20;
    /**
     * Published PNG size. Icons can be shown at up to ~32 UI units x the client's UI scale
     * (about 50-80 screen pixels), so 64 px keeps them sharp instead of being stretched.
     */
    private static final int ICON_PX = 64;
    /** Drawing canvas (2x the published size, downscaled for smooth edges). */
    private static final int CANVAS = ICON_PX * 2;
    /** Face raster before trimming; close to the final face size to keep texels crisp. */
    private static final int FACE_RASTER = 128;
    /**
     * Outline widths on the 128 px canvas: dark inner edge, then the threat-colour outer edge
     * (9 px = about 4.5 px on the published icon, so the colour reads at minimap size).
     */
    private static final int DARK_OUTLINE = 3, COLOUR_OUTLINE = 9;
    /** A face covering less than this share of its raster is treated as missing (e.g. invisible texture). */
    private static final double MIN_FACE_COVERAGE = 0.06;
    private static final long LOAD_TIMEOUT_MS = 2000L;
    private static final int DARK_EDGE = 0xFF14161E;
    private static final Color DISC = new Color(70, 78, 96, 235);
    private static final Color INITIALS = new Color(242, 242, 248, 255);

    /** Icon size for the current map: 20 units up to a 220 px map (22 at the default 240), up to 33 at 360 px. */
    public static int markerSize(DynamicMinimapSetting settings) {
        return settings.scaledMarkerSize(MARKER_SIZE); // Same growth as every other marker.
    }

    /** Pale "off" phase of the attacking pulse: the attacking colour blended 60% towards white. */
    public static int pulseColour(int rgb) {
        int r = (rgb >>> 16) & 0xFF, g = (rgb >>> 8) & 0xFF, b = rgb & 0xFF;
        return ((r + (255 - r) * 3 / 5) << 16) | ((g + (255 - g) * 3 / 5) << 8) | (b + (255 - b) * 3 / 5);
    }
    private static final Pattern ICON_NAME = Pattern.compile("[A-Za-z0-9_\\-]{1,96}");

    /** An extra part worn over the base model (hair, armour, saddle...). */
    record Attachment(String model, String texture) { }
    /** What a creature looks like; its hash is the icon key. */
    record Source(String role, String modelId, String model, String texture, List<Attachment> attachments) { }

    /** Icon key -> source description, filled on the world thread, read on the render pool. */
    private static final ConcurrentHashMap<String, Source> SOURCES = new ConcurrentHashMap<>();
    /** Bumped whenever SOURCES is cleared; per-viewer key caches then register their creatures again. */
    private static final AtomicInteger sourcesGeneration = new AtomicInteger();
    /**
     * A creature's uncoloured icon: 2x canvas PNG, and whether it is a face "sticker" or an initials disc.
     * {@code attempt} is 0 for a finished icon. Otherwise a game file wasn't loaded in time, so it may lack
     * parts: it is the {@code attempt}-th such drawing and is drawn again from {@code retryAt}.
     */
    private record Base(byte[] png, boolean sticker, int attempt, long retryAt) {
        /** Will be replaced by a better drawing if its files load. */
        boolean temporary() { return attempt > 0 && attempt <= SLOW_RETRIES; }
        boolean retryDue() { return temporary() && System.currentTimeMillis() >= retryAt; }
    }
    /** Time between drawings of an icon whose files loaded too slowly, and how often it is drawn again. */
    static final long SLOW_RETRY_MS = 10_000L;
    private static final int SLOW_RETRIES = 5;
    /** Set when a file wasn't loaded in time, so the drawing in progress on this thread may lack parts. */
    private static final ThreadLocal<Boolean> LOADED_SLOWLY = ThreadLocal.withInitial(() -> false);
    /** Icon key -> uncoloured base (shared by all players). Bounded: ~10-15 KB each. */
    private static final Map<String, Base> BASES = DapperMapUtil.lruMap(256, true);
    /** Icon key + edge colour -> finished, hashed PNG (shared; per-player paths via withPath). ~3-6 KB each. */
    private static final Map<String, DynamicAssetPublisher.PreparedAsset> ICONS = DapperMapUtil.lruMap(512, true);
    /** Per-key locks while a base icon is built, so players meeting a new creature type together render it once. */
    private static final ConcurrentHashMap<String, Object> BUILDING = new ConcurrentHashMap<>();

    private DynamicCreatureIcons() { }

    /**
     * Per-viewer cache of creature icon keys. A key is re-derived only when the entity's
     * Model object changes; only creatures shown in the latest scan are kept. World thread only.
     */
    public static final class KeyCache {
        /** {@code generation}: the SOURCES generation the key was registered in (see {@link #sourcesGeneration}). */
        private record Entry(Model model, String key, int generation) { }
        private final DapperMapUtil.ScanCache<Ref<EntityStore>, Entry> entries = new DapperMapUtil.ScanCache<>();

        /** The creature's icon key, reused from the last scan while its model is unchanged. */
        String key(Ref<EntityStore> ref, NPCComponent npc, ComponentAccessor<EntityStore> accessor) {
            Model model = null;
            try {
                ModelComponent component = accessor.getComponent(ref, ModelComponent.getComponentType());
                model = component == null ? null : component.getModel();
            } catch (RuntimeException ignored) { }
            Entry entry = this.entries.previous(ref);
            int generation = sourcesGeneration.get();
            // Re-register after SOURCES was cleared, so a creature that stayed in view keeps a resolvable key.
            if (entry == null || entry.model() != model || entry.generation() != generation)
                entry = new Entry(model, register(npc.getRoleName(), model), generation);
            this.entries.keep(ref, entry);
            return entry.key();
        }

        /** Keeps a pool member's key for the next scan without reading its model (hostile-only pool). */
        void carry(Ref<EntityStore> ref) { this.entries.carry(ref); }

        /** Keeps only creatures seen in the scan just finished. */
        void endScan() { this.entries.endScan(); }

        /** Forgets every creature (creatures hidden, or the player changed world). */
        void clear() { this.entries.clear(); }
    }

    // ---------------------------------------------------------------------------------
    // Player head icons
    // ---------------------------------------------------------------------------------

    /** Role prefix marking a player source ("player:<username>"); ':' never appears in creature roles. */
    static final String PLAYER_ROLE_PREFIX = "player:";

    static boolean isPlayer(Source source) {
        return source.role() != null && source.role().startsWith(PLAYER_ROLE_PREFIX);
    }

    /**
     * A texture path, optionally tinted: "path|gradient|RRGGBB" (gradient and colour may be
     * empty). Creature textures are plain paths and never contain '|'.
     * {@code fallbackRgb} is -1 when there is no base colour.
     */
    record TextureRef(String path, String gradient, int fallbackRgb) {
        /** Reads "path", or "path|gradient path|RRGGBB" for a tinted player skin part. */
        static TextureRef parse(String reference) {
            if (reference == null) return null;
            int bar = reference.indexOf('|');
            if (bar < 0) return new TextureRef(reference, null, -1);
            String[] parts = reference.split("\\|", -1);
            String gradient = parts.length > 1 && !parts[1].isEmpty() ? parts[1] : null;
            int rgb = -1;
            if (parts.length > 2 && parts[2].length() == 6) {
                try { rgb = Integer.parseInt(parts[2], 16); } catch (NumberFormatException ignored) { }
            }
            return new TextureRef(parts[0], gradient, rgb);
        }

        static String of(String path, String gradient, int fallbackRgb) {
            if (gradient == null && fallbackRgb < 0) return path;
            return path + "|" + (gradient == null ? "" : gradient) + "|" + (fallbackRgb < 0 ? "" : DapperMapUtil.hex6(fallbackRgb));
        }
    }

    /**
     * Per-viewer cache of other players' head icon keys. A key is re-derived only when the
     * player's skin object, worn helmet or helmet setting changes (skin parts are resolved
     * through the cosmetics registry: a few map lookups, on the world thread, rarely). Only
     * players shown in the latest scan are kept. World thread only.
     *
     * <p>The worn helmet (armour slots plus the wearer's hide-helmet setting) is re-read at most
     * every {@link #HELMET_RECHECK_MS}, or at once when the skin object or the viewer's helmet
     * setting changes, so a helmet swap shows within about a second.
     */
    public static final class PlayerKeyCache {
        static final long HELMET_RECHECK_MS = 750L;
        /** {@code withHelmet}: the setting the helmet was resolved for; {@code helmetAt}: when it was read. */
        private record Entry(Object skin, String helmet, boolean withHelmet, long helmetAt, String key, int generation) { }
        private final DapperMapUtil.ScanCache<Ref<EntityStore>, Entry> entries = new DapperMapUtil.ScanCache<>();

        /**
         * Icon key for another player. {@code withHelmet}: the viewer's "Player Icons: Helmet"
         * setting; the helmet is still left off when its wearer hides it in game.
         */
        String key(Ref<EntityStore> ref, String username, ComponentAccessor<EntityStore> accessor, boolean withHelmet) {
            com.hypixel.hytale.protocol.PlayerSkin skin = null;
            try {
                var component = accessor.getComponent(ref,
                        PlayerSkinComponent.getComponentType());
                skin = component == null ? null : component.getPlayerSkin();
            } catch (RuntimeException | LinkageError ignored) { }
            Entry entry = this.entries.previous(ref);
            int generation = sourcesGeneration.get();
            String helmet = null;
            long helmetAt = 0L;
            if (withHelmet) {
                long now = System.currentTimeMillis();
                // Reuse the last helmet read while it is fresh and nothing it depends on changed.
                if (entry != null && entry.withHelmet() && entry.skin() == skin && now - entry.helmetAt() < HELMET_RECHECK_MS) {
                    helmet = entry.helmet();
                    helmetAt = entry.helmetAt();
                } else {
                    helmet = wornHelmet(ref, accessor);
                    helmetAt = now;
                }
            }
            if (entry == null || entry.skin() != skin || entry.withHelmet() != withHelmet
                    || !Objects.equals(entry.helmet(), helmet) || entry.generation() != generation)
                entry = new Entry(skin, helmet, withHelmet, helmetAt, registerPlayer(username, skin, helmet), generation);
            else if (entry.helmetAt() != helmetAt)
                entry = new Entry(skin, helmet, withHelmet, helmetAt, entry.key(), generation); // Same key, fresh read time.
            this.entries.keep(ref, entry);
            return entry.key();
        }

        /** Keeps only players seen in the scan just finished. */
        void endScan() { this.entries.endScan(); }

        /** Forgets every player (players hidden, or the viewer changed world). */
        void clear() { this.entries.clear(); }
    }

    /**
     * Icon keys of a player's own head for the settings preview's player sample: {bare, with the
     * helmet they show} (the same key twice when no helmet shows), or null. Registers the head so
     * the render pool can draw it. World thread; once per settings page.
     */
    public static String[] previewPlayerKeys(Ref<EntityStore> ref, ComponentAccessor<EntityStore> accessor, String username) {
        try {
            var component = accessor.getComponent(ref,
                    PlayerSkinComponent.getComponentType());
            com.hypixel.hytale.protocol.PlayerSkin skin = component == null ? null : component.getPlayerSkin();
            if (skin == null) return null;
            String bare = registerPlayer(username, skin, null);
            String helmet = wornHelmet(ref, accessor);
            return new String[]{bare, helmet == null ? bare : registerPlayer(username, skin, helmet)};
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    /**
     * Item id of the helmet a player shows, or null: none worn, or hidden by the wearer's own
     * "hide helmet" setting where the world allows hiding (as the server decides for clients).
     */
    private static String wornHelmet(Ref<EntityStore> ref, ComponentAccessor<EntityStore> accessor) {
        try {
            var armour = accessor.getComponent(ref,
                    InventoryComponent.Armor.getComponentType());
            var container = armour == null ? null : armour.getInventory();
            if (container == null) return null;
            String helmet = null;
            for (short slot = 0; slot < container.getCapacity() && helmet == null; slot++) {
                var stack = container.getItemStack(slot);
                if (stack == null || stack.isEmpty()) continue;
                var item = stack.getItem();
                var armor = item == null ? null : item.getArmor();
                if (armor != null && armor.getArmorSlot() == ItemArmorSlot.Head) helmet = stack.getItemId();
            }
            if (helmet == null) return null;
            var settings = accessor.getComponent(ref,
                    PlayerSettings.getComponentType());
            if (settings != null && settings.hideHelmet()) {
                var world = accessor.getExternalData().getWorld();
                if (world == null || world.getGameplayConfig().getPlayerConfig().getArmorVisibilityOption().canHideHelmet()) return null;
            }
            return helmet;
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    /** Skin fields drawn for a head icon, in drawing order, with the cosmetic a helmet can hide. */
    private enum HeadPart {
        FACE(null), EYES(null), EYEBROWS(null), MOUTH(null), EARS(Cosmetic.Ear),
        SKIN_FEATURE(null), FACIAL_HAIR(Cosmetic.FacialHair),
        HAIRCUT(Cosmetic.Haircut), OVERTOP(Cosmetic.Overtop),
        CAPE(Cosmetic.Cape), EAR_ACCESSORY(Cosmetic.EarAccessory),
        FACE_ACCESSORY(Cosmetic.FaceAccessory),
        HEAD_ACCESSORY(Cosmetic.HeadAccessory);
        final Cosmetic hiddenAs;
        HeadPart(Cosmetic hiddenAs) { this.hiddenAs = hiddenAs; }
    }

    /**
     * Describes another player's head (skin parts and optional helmet) and returns its icon key.
     * Only head-related parts are listed; the renderer draws just the parts that hang off the
     * Head node. Works from registry data only, so modded cosmetics are drawn the same way.
     * World thread; called only when a player's skin or helmet changes.
     */
    static String registerPlayer(String username, com.hypixel.hytale.protocol.PlayerSkin skin, String helmetItemId) {
        return registerPlayer(cosmeticRegistry(), username, skin, helmetItemId == null ? null : helmetAttachment(helmetItemId));
    }

    /** A worn helmet: its model and texture, and the skin cosmetics it covers. */
    record Helmet(Attachment model, Set<Cosmetic> hides) { }

    /** Helmet item's model and covered cosmetics, or null (unknown item, or no model). */
    private static Helmet helmetAttachment(String itemId) {
        try {
            var item = Item.getAssetMap().getAsset(itemId);
            if (item == null || item.getModel() == null) return null;
            Set<Cosmetic> hidden = EnumSet.noneOf(Cosmetic.class);
            var armour = item.getArmor() == null ? null : item.getArmor().toPacket();
            if (armour != null && armour.cosmeticsToHide != null)
                for (var cosmetic : armour.cosmeticsToHide) if (cosmetic != null) hidden.add(cosmetic);
            return new Helmet(new Attachment(item.getModel(), item.getTexture()), hidden);
        } catch (RuntimeException | LinkageError ignored) {
            return null; // Item assets unavailable: the head is drawn without the helmet.
        }
    }

    /** Player head source from the cosmetics registry (null registry: initials). */
    static String registerPlayer(CosmeticRegistry registry, String username,
                                 com.hypixel.hytale.protocol.PlayerSkin skin, Helmet helmet) {
        String name = username == null || username.isBlank() ? "?" : username;
        String model = CosmeticRegistry.MODEL, texture = null;
        List<Attachment> attachments = new ArrayList<>();
        try {
            if (skin != null && registry != null) {
                // Body: the head's own model and skin-tone texture. Its texture id is the skin
                // tone, which face, ears and mouth parts (plain ids) are tinted with as well.
                var body = partId(skin.bodyCharacteristic);
                String skinTone = body == null ? null : body.textureId;
                var bodyPart = body == null ? null : registry.getBodyCharacteristics().get(body.assetId);
                if (bodyPart != null) {
                    Attachment resolved = resolvePart(registry, bodyPart, body, skinTone);
                    if (resolved != null) {
                        if (resolved.model() != null) model = resolved.model();
                        texture = resolved.texture();
                    }
                }
                // What the helmet covers (e.g. haircut, ears) is left out; its model goes on last.
                Set<Cosmetic> hidden = helmet == null ? Set.of() : helmet.hides();
                for (HeadPart part : HeadPart.values()) {
                    if (part.hiddenAs != null && hidden.contains(part.hiddenAs)) continue;
                    String id = switch (part) {
                        case FACE -> skin.face; case EYES -> skin.eyes; case EYEBROWS -> skin.eyebrows;
                        case MOUTH -> skin.mouth; case EARS -> skin.ears; case SKIN_FEATURE -> skin.skinFeature;
                        case FACIAL_HAIR -> skin.facialHair; case HAIRCUT -> skin.haircut; case OVERTOP -> skin.overtop;
                        case CAPE -> skin.cape; case EAR_ACCESSORY -> skin.earAccessory;
                        case FACE_ACCESSORY -> skin.faceAccessory; case HEAD_ACCESSORY -> skin.headAccessory;
                    };
                    var parsed = partId(id);
                    if (parsed == null) continue;
                    var parts = switch (part) {
                        case FACE -> registry.getFaces(); case EYES -> registry.getEyes(); case EYEBROWS -> registry.getEyebrows();
                        case MOUTH -> registry.getMouths(); case EARS -> registry.getEars(); case SKIN_FEATURE -> registry.getSkinFeatures();
                        case FACIAL_HAIR -> registry.getFacialHairs(); case HAIRCUT -> registry.getHaircuts();
                        case OVERTOP -> registry.getOvertops(); case CAPE -> registry.getCapes();
                        case EAR_ACCESSORY -> registry.getEarAccessories(); case FACE_ACCESSORY -> registry.getFaceAccessories();
                        case HEAD_ACCESSORY -> registry.getHeadAccessories();
                    };
                    var skinPart = parts == null ? null : parts.get(parsed.assetId);
                    if (skinPart == null) continue;
                    Attachment resolved = resolvePart(registry, skinPart, parsed, skinTone);
                    // A part with only a texture (e.g. a face painted onto the head) is drawn as the
                    // head model again with that texture, over the base skin.
                    // Only the head block itself gets such a texture: the head's child nodes
                    // (hidden fittings) would otherwise show it as skin-coloured shapes.
                    if (resolved != null && resolved.texture() != null)
                        attachments.add(resolved.model() != null ? resolved : new Attachment(HEAD_ONLY + model, resolved.texture()));
                }
                if (helmet != null) attachments.add(helmet.model());
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Cosmetics unavailable: the icon falls back to the player's initials.
        }
        return remember(new Source(PLAYER_ROLE_PREFIX + name, "Player", model, texture, List.copyOf(attachments)));
    }

    /** Model prefix of a texture-only skin part: drawn on the head node's own box only, not its children. */
    static final String HEAD_ONLY = "head-only|";

    /** "Asset.Texture.Variant" skin id (texture and variant optional), or null for none. */
    private static com.hypixel.hytale.server.core.cosmetics.PlayerSkin.PlayerSkinPartId partId(String id) {
        if (id == null || id.isBlank()) return null;
        try {
            return com.hypixel.hytale.server.core.cosmetics.PlayerSkin.PlayerSkinPartId.fromString(id);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Model and texture of one skin part, following the same rules the server uses to validate
     * a skin: a gradient-set part is its greyscale texture tinted by the chosen gradient; other
     * parts pick a texture by id (from the variant when the part has variants). Parts given as
     * a plain id (face, ears, mouth) take the skin-tone gradient. Null when nothing resolves.
     */
    private static Attachment resolvePart(CosmeticRegistry registry,
                                          PlayerSkinPart part,
                                          com.hypixel.hytale.server.core.cosmetics.PlayerSkin.PlayerSkinPartId id,
                                          String skinTone) {
        var variant = id.variantId != null && part.getVariants() != null ? part.getVariants().get(id.variantId) : null;
        String model = variant != null && variant.getModel() != null ? variant.getModel() : part.getModel();
        String greyscale = variant != null && variant.getGreyscaleTexture() != null
                ? variant.getGreyscaleTexture() : part.getGreyscaleTexture();
        // Gradient-tinted part (skin tone, hair colour, ...).
        if (part.getGradientSet() != null && greyscale != null) {
            String tinted = tintedTexture(registry, greyscale, part.getGradientSet(), id.textureId, skinTone);
            if (tinted != null) return new Attachment(model, tinted);
        }
        // Fixed textures, chosen by id.
        var textures = variant != null && variant.getTextures() != null ? variant.getTextures() : part.getTextures();
        if (textures != null && !textures.isEmpty()) {
            var chosen = id.textureId != null ? textures.get(id.textureId) : null;
            if (chosen == null) chosen = textures.values().iterator().next();
            if (chosen.getTexture() != null) return new Attachment(model, chosen.getTexture());
        }
        return greyscale != null ? new Attachment(model, greyscale) : null;
    }

    /** First "#RRGGBB" of a part's base colours, or -1. */
    private static int baseColour(String[] colours) {
        if (colours == null) return -1;
        for (String colour : colours) {
            if (colour == null) continue;
            String hex = colour.startsWith("#") ? colour.substring(1) : colour;
            if (hex.length() < 6) continue;
            try { return Integer.parseInt(hex.substring(0, 6), 16); } catch (NumberFormatException ignored) { }
        }
        return -1;
    }

    /** Describes a creature's appearance and returns its icon key. World thread; called rarely. */
    static String register(String role, Model model) {
        String modelId = null, modelPath = null, texture = null;
        List<Attachment> attachments = new ArrayList<>();
        if (model != null) {
            modelId = model.getModelAssetId();
            modelPath = model.getModel();
            // Player-model NPCs (Outlanders, Santa, pirate skeletons, ...) use greyscale skin, hair
            // and cloth textures tinted by a gradient, like player skins; untinted they drew grey.
            CosmeticRegistry registry = null;
            if (model.getGradientSet() != null || hasGradientPart(model.getAttachments())) registry = cosmeticRegistry();
            texture = gradientTexture(registry, model.getTexture(), model.getGradientSet(), model.getGradientId());
            ModelAttachment[] worn = model.getAttachments();
            if (worn != null) for (ModelAttachment part : worn)
                if (part != null && part.getModel() != null) attachments.add(new Attachment(part.getModel(),
                        gradientTexture(registry, part.getTexture(), part.getGradientSet(), part.getGradientId())));
        }
        return remember(new Source(role, modelId, modelPath, texture, List.copyOf(attachments)));
    }

    /** True when any attachment is gradient-tinted (most creatures have none: no registry lookup then). */
    private static boolean hasGradientPart(ModelAttachment[] parts) {
        if (parts != null) for (ModelAttachment part : parts) if (part != null && part.getGradientSet() != null) return true;
        return false;
    }

    /** The cosmetics registry (gradient sets), or null when unavailable. */
    private static CosmeticRegistry cosmeticRegistry() {
        try {
            var module = CosmeticsModule.get();
            return module == null ? null : module.getRegistry();
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /**
     * A model or attachment texture tinted the way the client tints it: a greyscale texture with
     * a gradient set (Skin, Hair, Colored_Cotton, ...) takes the named gradient (the set's first
     * when the id is missing), as player skin parts do. Untinted textures are returned as they are.
     */
    static String gradientTexture(CosmeticRegistry registry,
                                  String texture, String gradientSet, String gradientId) {
        if (texture == null || gradientSet == null || registry == null) return texture;
        try {
            String tinted = tintedTexture(registry, texture, gradientSet, gradientId, null);
            return tinted != null ? tinted : texture;
        } catch (RuntimeException unreadable) {
            return texture;
        }
    }

    /**
     * {@code texture} tinted by a gradient from {@code gradientSet}: the gradient named
     * {@code gradientId}, else {@code fallbackId}, else the set's first. Null when the set has
     * no gradients. Shared by skin parts and model attachments.
     */
    private static String tintedTexture(CosmeticRegistry registry,
                                        String texture, String gradientSet, String gradientId, String fallbackId) {
        var set = registry.getGradientSets().get(gradientSet);
        var gradients = set == null ? null : set.getGradients();
        if (gradients == null || gradients.isEmpty()) return null;
        var gradient = gradientId != null ? gradients.get(gradientId) : null;
        if (gradient == null && fallbackId != null) gradient = gradients.get(fallbackId);
        if (gradient == null) gradient = gradients.values().iterator().next();
        return TextureRef.of(texture, gradient.getTexture(), baseColour(gradient.getBaseColor()));
    }

    /** Stores a source under its key (64-bit FNV-1a of its description) and returns the key. */
    private static String remember(Source source) {
        // 64-bit FNV-1a of the description: short, stable and safe in an asset path.
        String key = Long.toHexString(DapperMapUtil.fnv64(DapperMapUtil.FNV64_OFFSET, source.toString()));
        if (SOURCES.size() >= 4096 && !SOURCES.containsKey(key)) {
            SOURCES.clear(); // Bounded; keys re-register (KeyCache sees the new generation).
            sourcesGeneration.incrementAndGet(); // Atomic: world threads of different worlds may clear at once.
        }
        SOURCES.putIfAbsent(key, source);
        return key;
    }

    /**
     * Returned by prepareAsset while another render thread is building this creature's base
     * icon. Not a failure: callers retry later without a back-off. Never sent to a client.
     */
    public static final DynamicAssetPublisher.PreparedAsset BUSY =
            DynamicAssetPublisher.prepare("UI/DapperMap/creature-busy.png", new byte[]{0});

    /**
     * Per-player asset for an icon key with its threat-colour edge, building the shared base
     * icon on first use and each colour variant only when that colour is needed. Render pool only.
     */
    public static DynamicAssetPublisher.PreparedAsset prepareAsset(String key, String playerSlug, int rgb) {
        return prepareAsset(key, playerSlug, rgb, CREATURE_ICON_PREFIX);
    }

    /** Player head icon for a viewer: same shared build and colour variants, under the player- prefix. */
    public static DynamicAssetPublisher.PreparedAsset preparePlayerAsset(String key, String playerSlug, int rgb) {
        return prepareAsset(key, playerSlug, rgb, PLAYER_ICON_PREFIX);
    }

    /** {@code pathPrefix}: per-viewer path prefix (creature- or player-); the shared caches don't depend on it. */
    private static DynamicAssetPublisher.PreparedAsset prepareAsset(String key, String playerSlug, int rgb, String pathPrefix) {
        if (key == null || playerSlug == null) return null;
        String hex = DapperMapUtil.hex6(rgb);
        String variant = key + "-" + hex;
        DynamicAssetPublisher.PreparedAsset shared = ICONS.get(variant);
        if (shared == null) {
            Base base = baseFor(key);
            if (base == BUSY_BASE) return BUSY;
            if (base == null) return null;
            // An unfinished icon gets its own name, so the finished one is a new image to clients.
            if (base.attempt() > 0) {
                variant += (base.temporary() ? TEMPORARY : "-partial") + base.attempt();
                shared = ICONS.get(variant);
            }
            if (shared == null) {
                shared = DynamicAssetPublisher.prepare("UI/DapperMap/creature-" + variant + ".png", colourise(base, rgb));
                if (shared == null) return null;
                ICONS.put(variant, shared);
            }
        }
        return shared.withPath(pathPrefix + playerSlug + "-" + variant + ".png");
    }

    /** In the names of icons that will be replaced once their files have loaded. */
    private static final String TEMPORARY = "-retry";

    /** Whether an icon may lack parts and should be asked for again after {@link #SLOW_RETRY_MS}. */
    static boolean isTemporary(DynamicAssetPublisher.PreparedAsset asset) {
        return asset != null && asset.path().contains(TEMPORARY);
    }

    /** Returned by {@link #baseFor} while another render thread is building the same base icon. */
    private static final Base BUSY_BASE = new Base(new byte[0], false, 0, 0L);

    /**
     * A key's uncoloured base icon: from memory, the disk cache, or drawn now. {@link #BUSY_BASE}
     * while another thread is drawing it; null when it can't be drawn. Render pool only.
     */
    private static Base baseFor(String key) {
        Base base = BASES.get(key);
        if (base != null && !base.retryDue()) return base;
        Source source = SOURCES.get(key); // Null when SOURCES was cleared (bounded).
        // One render per creature type. A second request doesn't wait (which would park
        // a shared render thread for the whole model render): it returns BUSY_BASE and the
        // caller simply asks again on a later projection.
        Object mine = new Object();
        if (BUILDING.putIfAbsent(key, mine) != null) return base != null ? base : BUSY_BASE;
        try {
            Base unfinished = BASES.get(key); // Null unless an earlier drawing may lack parts.
            base = unfinished;
            if (base == null || base.retryDue()) {
                if (source == null) return unfinished;
                // Saved from an earlier server run with the same model/texture files?
                // Skips the 15-60 ms model render. The file name includes the assets'
                // content hashes, so an updated asset pack redraws the icon.
                String content = contentHash(source);
                base = loadCachedBase(key, content);
                if (base == null) {
                    base = renderBase(source);
                    if (base == null) return unfinished;
                    if (base.attempt() > 0 && unfinished != null)
                        base = new Base(base.png(), base.sticker(), unfinished.attempt() + 1, base.retryAt());
                    storeCachedBase(key, content, base);
                }
                BASES.put(key, base);
            }
            return base;
        } finally {
            BUILDING.remove(key, mine);
        }
    }

    /**
     * Uncoloured creature face for other mods (see DapperMapIcons): the same shared image the
     * minimap's icons are made from. Null while its files are loading slowly. Never call on a world thread.
     */
    public static byte[] creatureFace(String role, Model model) {
        return sharedFace(register(role, model));
    }

    /** Uncoloured player head for other mods, with the given helmet (null: none). Never call on a world thread. */
    public static byte[] playerFace(String username, com.hypixel.hytale.protocol.PlayerSkin skin, String helmetItemId) {
        return sharedFace(registerPlayer(username, skin, helmetItemId));
    }

    /** Longest wait for a face the minimap is drawing at the same moment (a render takes 15-60 ms). */
    private static final long SHARED_FACE_WAIT_MS = 3000L;

    private static byte[] sharedFace(String key) {
        long deadline = System.currentTimeMillis() + SHARED_FACE_WAIT_MS;
        Base base;
        while ((base = baseFor(key)) == BUSY_BASE) {
            if (System.currentTimeMillis() > deadline) return null;
            try {
                Thread.sleep(20L);
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        // Other mods keep what they get, so they never get an icon that may lack parts.
        return base == null || base.attempt() > 0 ? null : base.png().clone(); // The shared array must never be changed.
    }

    /** Path prefix of every per-player creature icon ("...creature-<player>-<key>-<RRGGBB>.png"). */
    private static final String CREATURE_ICON_PREFIX = "UI/DapperMap/creature-";
    /** Path prefix of other players' head icons ("...player-<viewer>-<key>-<RRGGBB>.png"), apart from creature- icons. */
    private static final String PLAYER_ICON_PREFIX = "UI/DapperMap/player-";

    /**
     * PNG of a creature type's icon edged in {@code rgb}, for the settings preview's colour
     * samples. Reuses (and fills) the shared colour-variant cache, so a colour shown here is
     * ready if the live minimap needs it. Null when the icon can't be built. Render pool only.
     */
    public static byte[] previewIcon(String key, int rgb) {
        DynamicAssetPublisher.PreparedAsset asset = prepareAsset(key, "preview", rgb);
        return asset == null || asset == BUSY ? null : asset.data();
    }

    // ---------------------------------------------------------------------------------
    // Disk cache of uncoloured base icons (survives server restarts)
    // ---------------------------------------------------------------------------------

    /**
     * Bump when the icon drawing changes, so icons saved by older versions are replaced.
     * v2: names are "v2-<icon key>-<asset content hash>.png" (v1 files are pruned).
     * v3: depth-buffered model drawing (older icons are redrawn once, then pruned).
     * v4: shape offsets also move a node's children (as the game places them).
     * v5: mirrored and turned textures are read the way the game reads them.
     * v6: icons drawn while a file was loading slowly are no longer saved (older ones may lack parts).
     */
    private static final String CACHE_VERSION = "v6";
    /** Largest file accepted from the cache (a base icon is ~10-15 KB). */
    private static final int CACHE_FILE_LIMIT = 512 * 1024;
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    /** Cache folder, or null when the disk cache is off. */
    private static volatile Path cacheDir;
    private static volatile long cacheMaxBytes;
    /** Bytes currently in the cache folder; -1 until it is first scanned. */
    private static final AtomicLong CACHE_BYTES = new AtomicLong(-1);
    private static final AtomicInteger CACHE_HITS = new AtomicInteger();

    /** Called once from plugin setup. Face icons are saved under {@code dir}, up to {@code maxBytes}. */
    public static void configureDiskCache(Path dir, boolean enabled, long maxBytes) {
        cacheDir = enabled ? dir : null;
        cacheMaxBytes = Math.max(1024L * 1024L, maxBytes);
        CACHE_BYTES.set(-1);
    }

    /** One-line cache summary for /dappermap admin stats. */
    public static String cacheSummary() {
        long disk = CACHE_BYTES.get();
        return "creature sources " + SOURCES.size() + ", base icons " + BASES.size()
                + ", icon variants " + ICONS.size()
                + (cacheDir == null ? ", disk cache off"
                : ", disk cache " + (disk < 0 ? "not yet used" : (disk / 1024) + " KB") + " (" + CACHE_HITS.get() + " loaded from disk)");
    }

    /**
     * 64-bit FNV-1a of the content hashes of a creature's model, texture and attachment
     * files (precomputed by the asset registry, so no file is read). Changes whenever an
     * asset pack update changes any of them. Render pool only.
     */
    static String contentHash(Source source) {
        long hash = DapperMapUtil.FNV64_OFFSET;
        hash = fnv(hash, DapperMapUtil.commonAssetHash(commonName(source.model())));
        hash = textureHash(hash, source.texture());
        for (Attachment part : source.attachments()) {
            String model = part.model() != null && part.model().startsWith(HEAD_ONLY)
                    ? part.model().substring(HEAD_ONLY.length()) : part.model(); // Players' texture-only parts.
            hash = fnv(hash, DapperMapUtil.commonAssetHash(commonName(model)));
            hash = textureHash(hash, part.texture());
        }
        return Long.toHexString(hash);
    }

    /**
     * Folds a texture reference into the content hash. A plain path (every creature texture)
     * hashes on its own, which keeps the names of icons already saved on disk; a tinted player
     * texture also folds in its gradient image.
     */
    private static long textureHash(long hash, String reference) {
        TextureRef ref = TextureRef.parse(reference);
        hash = fnv(hash, DapperMapUtil.commonAssetHash(commonName(ref == null ? reference : ref.path())));
        if (ref != null && ref.gradient() != null) hash = fnv(hash, DapperMapUtil.commonAssetHash(commonName(ref.gradient())));
        return hash;
    }

    private static long fnv(long hash, String text) {
        hash = DapperMapUtil.fnv64(hash, text == null ? "-" : text);
        return (hash ^ '|') * 0x100000001b3L; // Separator: "ab"+"c" never equals "a"+"bc".
    }

    /** True for up to 16 lower-case hex digits, the only text accepted into cache file names. */
    private static boolean plainHex(String text) {
        if (text == null || text.isEmpty() || text.length() > 16) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false;
        }
        return true;
    }

    /** File for an icon key and content hash; null when the cache is off or either isn't plain hex. */
    private static Path cacheFile(String key, String content) {
        Path dir = cacheDir;
        // Never build paths from other text.
        if (dir == null || !plainHex(key) || !plainHex(content)) return null;
        return dir.resolve(CACHE_VERSION + "-" + key + "-" + content + ".png");
    }

    /** Saved face icon for this creature type and asset content, or null. Render pool only. */
    private static Base loadCachedBase(String key, String content) {
        Path file = cacheFile(key, content);
        if (file == null) return null;
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > CACHE_FILE_LIMIT) return null;
            byte[] png = Files.readAllBytes(file);
            if (png.length < PNG_SIGNATURE.length
                    || !Arrays.equals(png, 0, PNG_SIGNATURE.length, PNG_SIGNATURE, 0, PNG_SIGNATURE.length)) return null;
            // Recently used icons are kept when the cache is pruned (oldest first).
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
            CACHE_HITS.incrementAndGet();
            return new Base(png, true, 0, 0L);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Saves a finished face icon. Initials badges, and icons that may lack a part whose file didn't
     * load in time, are not saved: they get another chance after a restart. Render pool only.
     */
    private static void storeCachedBase(String key, String content, Base base) {
        Path file = cacheFile(key, content);
        if (file == null || base == null || !base.sticker() || base.attempt() > 0 || base.png().length > CACHE_FILE_LIMIT) return;
        try {
            // Atomic where the file system supports it, so a reader never sees half a file.
            DapperMapUtil.writeAtomically(file, base.png());
            // Drop this creature's icons drawn from older asset versions (rare: only on a store).
            try (var older = Files.newDirectoryStream(file.getParent(), CACHE_VERSION + "-" + key + "-*.png")) {
                for (Path stale : older) {
                    if (stale.equals(file)) continue;
                    long size = Files.size(stale);
                    if (Files.deleteIfExists(stale) && CACHE_BYTES.get() >= 0) CACHE_BYTES.addAndGet(-size);
                }
            }
            if (CACHE_BYTES.get() < 0) pruneCache(); // First write this run: measure the folder.
            else if (CACHE_BYTES.addAndGet(base.png().length) > cacheMaxBytes) pruneCache();
        } catch (IOException | RuntimeException ignored) {
            // A read-only or full disk only means icons are rendered again next time.
        }
    }

    /**
     * Measures the cache folder, removes icons saved by older versions, and deletes the
     * least recently used icons until it is under 80% of the size limit.
     */
    private static synchronized void pruneCache() {
        Path dir = cacheDir;
        if (dir == null) return;
        record Entry(Path path, long size, long modified) { }
        List<Entry> entries = new ArrayList<>();
        long total = 0;
        try (var files = Files.list(dir)) {
            for (Path path : (Iterable<Path>) files::iterator) {
                String name = path.getFileName().toString();
                if (!name.endsWith(".png") && !name.endsWith(".tmp")) continue;
                var attributes = Files.readAttributes(path, BasicFileAttributes.class);
                boolean staleTemp = name.endsWith(".tmp")
                        && System.currentTimeMillis() - attributes.lastModifiedTime().toMillis() > 60_000L;
                if (staleTemp || (!name.endsWith(".tmp") && !name.startsWith(CACHE_VERSION + "-"))) {
                    Files.deleteIfExists(path); // Interrupted write or older icon style.
                    continue;
                }
                if (name.endsWith(".tmp")) continue; // Another render thread is writing it right now.
                entries.add(new Entry(path, attributes.size(), attributes.lastModifiedTime().toMillis()));
                total += attributes.size();
            }
        } catch (IOException | RuntimeException ignored) {
            CACHE_BYTES.compareAndSet(-1, 0); // Don't re-list the folder on every store.
            return;
        }
        if (total > cacheMaxBytes) {
            entries.sort(Comparator.comparingLong(Entry::modified)); // Oldest first.
            long target = cacheMaxBytes * 8 / 10;
            for (Entry entry : entries) {
                if (total <= target) break;
                try {
                    Files.deleteIfExists(entry.path());
                    total -= entry.size();
                } catch (IOException ignored) { }
            }
        }
        CACHE_BYTES.set(total);
    }

    /** Model face, then portrait crop, then initials; returned uncoloured. */
    static Base renderBase(Source source) {
        LOADED_SLOWLY.set(false);
        BufferedImage face = null;
        try { face = ModelFace.render(source); } catch (RuntimeException | LinkageError ignored) { }
        if (face == null) {
            // Players have no generated portrait: a missing head goes straight to their initials.
            if (!isPlayer(source)) try { face = portrait(source); } catch (RuntimeException | LinkageError ignored) { }
            if (!LOADED_SLOWLY.get()) reportFallback(source, face != null);
        }
        Base base = base(face, initials(source));
        return base == null || !LOADED_SLOWLY.get() ? base
                : new Base(base.png(), base.sticker(), 1, System.currentTimeMillis() + SLOW_RETRY_MS);
    }

    /** Logs once per creature type when no model face could be drawn (helps check mod packs). */
    private static void reportFallback(Source source, boolean portrait) {
        if (isPlayer(source)) {
            // One line per server run for players: their skins all share the same parts.
            DapperMapUtil.logInfoOnce("player-head",
                    "DapperMap: could not draw a head icon for player '%s' (model '%s', %d skin parts); using initials.",
                    source.role().substring(PLAYER_ROLE_PREFIX.length()), source.model(), source.attachments().size());
            return;
        }
        String name = source.role() != null ? source.role() : String.valueOf(source.modelId());
        DapperMapUtil.logInfoOnce("creature:" + name,
                "DapperMap: no model face for creature '%s' (model '%s'); using its %s icon.",
                name, source.model(), portrait ? "portrait" : "initials");
    }

    // ---------------------------------------------------------------------------------
    // Icon composition
    // ---------------------------------------------------------------------------------

    /**
     * Face icons are "stickers": the face trimmed to its outline, scaled to fill the icon and
     * edged dark here; the outer edge is added per threat colour by {@link #colourise}.
     * Creatures without a face image get a disc with their initials. Drawn at 2x.
     */
    static Base base(BufferedImage face, String initials) {
        BufferedImage trimmed = face == null ? null : trimToSquare(face);
        BufferedImage canvas = new BufferedImage(CANVAS, CANVAS, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (trimmed != null) {
                // Leave room for both outlines around the scaled face.
                int margin = DARK_OUTLINE + COLOUR_OUTLINE + 2, inner = CANVAS - 2 * margin;
                g.drawImage(trimmed, margin, margin, inner, inner, null);
            } else {
                g.setColor(DISC);
                g.fillOval(6, 6, CANVAS - 12, CANVAS - 12);
                // Two letters at most; shrink the font until they fit inside the ring.
                int size = 60;
                Font font;
                FontMetrics metrics;
                do {
                    font = new Font(Font.SANS_SERIF, Font.BOLD, size);
                    metrics = g.getFontMetrics(font);
                } while (metrics.stringWidth(initials) > CANVAS - 44 && --size > 24);
                g.setFont(font);
                int x = (CANVAS - metrics.stringWidth(initials)) / 2;
                int y = (CANVAS - metrics.getHeight()) / 2 + metrics.getAscent();
                g.setColor(new Color(0, 0, 0, 140));
                g.drawString(initials, x + 2, y + 2);
                g.setColor(INITIALS);
                g.drawString(initials, x, y);
            }
        } finally {
            g.dispose();
        }
        if (trimmed != null) outline(canvas, DARK_OUTLINE, DARK_EDGE, null);
        byte[] png = DapperMapUtil.encodePng(canvas, 2048);
        return png == null ? null : new Base(png, trimmed != null, 0, 0L);
    }

    /** Adds the threat-colour edge (sticker) or ring (initials disc), then downscales to ICON_PX. */
    static byte[] colourise(Base base, int rgb) {
        BufferedImage canvas = DapperMapUtil.decodeImage(base.png());
        if (canvas == null) return null;
        if (canvas.getType() != BufferedImage.TYPE_INT_ARGB) {
            BufferedImage converted = new BufferedImage(canvas.getWidth(), canvas.getHeight(), BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = converted.createGraphics();
            g.drawImage(canvas, 0, 0, null);
            g.dispose();
            canvas = converted;
        }
        int argb = 0xFF000000 | (rgb & 0xFFFFFF);
        if (base.sticker()) {
            outline(canvas, COLOUR_OUTLINE, argb, exterior(canvas));
        } else {
            Graphics2D g = canvas.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(new Color(argb, true));
                g.setStroke(new BasicStroke(14F)); // Matches the thicker sticker edge.
                g.drawOval(9, 9, CANVAS - 19, CANVAS - 19);
            } finally {
                g.dispose();
            }
        }
        return DapperMapUtil.encodePng(scale(canvas, ICON_PX), 2048);
    }

    /** Crops to the visible pixels and centres them on a transparent square. */
    private static BufferedImage trimToSquare(BufferedImage image) {
        int[] box = DapperMapUtil.opaqueBounds(image, 16);
        if (box == null) return null;
        int width = box[2] - box[0], height = box[3] - box[1], side = Math.max(width, height);
        BufferedImage square = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = square.createGraphics();
        try {
            g.drawImage(image.getSubimage(box[0], box[1], width, height), (side - width) / 2, (side - height) / 2, null);
        } finally {
            g.dispose();
        }
        return square;
    }

    /**
     * Transparent pixels connected to the canvas border (the outside of the silhouette), so
     * the threat colour edges the outline only and never fills see-through holes in a face.
     */
    private static boolean[] exterior(BufferedImage canvas) {
        int width = canvas.getWidth(), height = canvas.getHeight();
        int[] pixels = canvas.getRGB(0, 0, width, height, null, 0, width);
        boolean[] outside = new boolean[width * height];
        int[] queue = new int[width * height];
        int head = 0, tail = 0;
        for (int i = 0; i < width * height; i++) {
            int x = i % width, y = i / width;
            if ((x == 0 || y == 0 || x == width - 1 || y == height - 1) && (pixels[i] >>> 24) == 0) { outside[i] = true; queue[tail++] = i; }
        }
        while (head < tail) { // Breadth-first flood fill over fully transparent pixels.
            int i = queue[head++], x = i % width, y = i / width;
            // Left, right, up, down (no per-pixel array allocation).
            if (x > 0) tail = floodVisit(i - 1, pixels, outside, queue, tail);
            if (x < width - 1) tail = floodVisit(i + 1, pixels, outside, queue, tail);
            if (y > 0) tail = floodVisit(i - width, pixels, outside, queue, tail);
            if (y < height - 1) tail = floodVisit(i + width, pixels, outside, queue, tail);
        }
        return outside;
    }

    /** Marks a transparent, unvisited pixel as outside and queues it; returns the new queue tail. */
    private static int floodVisit(int pixel, int[] pixels, boolean[] outside, int[] queue, int tail) {
        if (!outside[pixel] && (pixels[pixel] >>> 24) == 0) {
            outside[pixel] = true;
            queue[tail++] = pixel;
        }
        return tail;
    }

    /**
     * Adds a solid edge of {@code width} pixels around everything visible on the canvas
     * (a square max-filter of the alpha channel, done separably: two cheap 1-D passes).
     * When {@code only} is given, only those pixels may receive the edge.
     */
    private static void outline(BufferedImage canvas, int edgeWidth, int argb, boolean[] only) {
        int canvasWidth = canvas.getWidth(), canvasHeight = canvas.getHeight();
        int[] pixels = canvas.getRGB(0, 0, canvasWidth, canvasHeight, null, 0, canvasWidth);
        int[] alpha = new int[canvasWidth * canvasHeight], horizontal = new int[canvasWidth * canvasHeight];
        for (int i = 0; i < pixels.length; i++) alpha[i] = pixels[i] >>> 24;
        for (int y = 0; y < canvasHeight; y++)
            for (int x = 0; x < canvasWidth; x++) {
                int best = 0;
                for (int dx = Math.max(0, x - edgeWidth); dx <= Math.min(canvasWidth - 1, x + edgeWidth); dx++) best = Math.max(best, alpha[y * canvasWidth + dx]);
                horizontal[y * canvasWidth + x] = best;
            }
        int colour = argb & 0xFFFFFF;
        for (int x = 0; x < canvasWidth; x++)
            for (int y = 0; y < canvasHeight; y++) {
                int best = 0;
                for (int dy = Math.max(0, y - edgeWidth); dy <= Math.min(canvasHeight - 1, y + edgeWidth); dy++) best = Math.max(best, horizontal[dy * canvasWidth + x]);
                int i = y * canvasWidth + x, pixelAlpha = pixels[i] >>> 24;
                if (best == 0 || pixelAlpha == 255 || (only != null && !only[i] && pixelAlpha == 0)) continue;
                // Composite the original pixel over the edge colour.
                int red = (((pixels[i] >>> 16) & 0xFF) * pixelAlpha + ((colour >>> 16) & 0xFF) * (255 - pixelAlpha)) / 255;
                int green = (((pixels[i] >>> 8) & 0xFF) * pixelAlpha + ((colour >>> 8) & 0xFF) * (255 - pixelAlpha)) / 255;
                int blue = ((pixels[i] & 0xFF) * pixelAlpha + (colour & 0xFF) * (255 - pixelAlpha)) / 255;
                int resultAlpha = Math.max(pixelAlpha, best);
                pixels[i] = (resultAlpha << 24) | (red << 16) | (green << 8) | blue;
            }
        canvas.setRGB(0, 0, canvasWidth, canvasHeight, pixels, 0, canvasWidth);
    }

    /** "Wyvern_Fire" -> "WF", "SkeletonArcher" -> "SA", "Yeti" -> "Ye", unknown -> "?". */
    static String initials(Source source) {
        String name = source.role() != null && !source.role().isBlank() ? source.role() : source.modelId();
        // Players: their username ("player:Scyphoz" -> "Sc").
        if (isPlayer(source)) name = source.role().substring(PLAYER_ROLE_PREFIX.length());
        if (name == null || name.isBlank()) return "?";
        String spaced = name.replaceAll("([a-z])([A-Z])", "$1 $2");
        List<String> words = new ArrayList<>();
        for (String word : spaced.split("[_\\-\\s.]+")) if (!word.isEmpty() && Character.isLetterOrDigit(word.charAt(0))) words.add(word);
        if (words.isEmpty()) return "?";
        if (words.size() == 1) {
            String word = words.get(0);
            return word.length() == 1 ? word.toUpperCase(Locale.ROOT)
                    : word.substring(0, 1).toUpperCase(Locale.ROOT) + word.substring(1, 2).toLowerCase(Locale.ROOT);
        }
        return (words.get(0).substring(0, 1) + words.get(1).substring(0, 1)).toUpperCase(Locale.ROOT);
    }

    /**
     * Head crop of a generated portrait. Portraits are side-on full-body renders facing left:
     * upright creatures keep the top square, long creatures the left (head) square.
     */
    static BufferedImage portrait(Source source) {
        List<String> paths = new ArrayList<>();
        for (String name : new String[]{source.role(), source.modelId()})
            if (name != null && ICON_NAME.matcher(name).matches()) paths.add("Icons/ModelsGenerated/" + name + ".png");
        if (source.modelId() != null) {
            try {
                ModelAsset asset = ModelAsset.getAssetMap().getAsset(source.modelId());
                String icon = asset == null ? null : asset.getIcon();
                if (icon != null) paths.add(icon); // readImage cleans the path (and rejects "..").
            } catch (RuntimeException ignored) { }
        }
        for (String path : paths) {
            BufferedImage image = readImage(path);
            if (image == null) continue;
            int[] box = DapperMapUtil.opaqueBounds(image, 16);
            if (box == null) continue;
            int width = box[2] - box[0], height = box[3] - box[1];
            int side = Math.min(width, height);
            return image.getSubimage(box[0], box[1], side, side);
        }
        return null;
    }

    // ---------------------------------------------------------------------------------
    // Model face renderer
    // ---------------------------------------------------------------------------------

    /**
     * Orthographic front view of a blockymodel's head subtree. The head node's own pose is
     * ignored so the face always looks straight out; child rotations are honoured. A per-pixel
     * depth buffer decides what is in front, with alpha cut-out and simple flat shading.
     */
    static final class ModelFace {
        private ModelFace() { }

        /**
         * One textured parallelogram: origin, two edge vectors, and its texture rectangle.
         * {@code inverted}: from a negatively stretched (mirrored) shape, so its outward side is b x a
         * reversed.
         */
        private record Face(double[] origin, double[] a, double[] b, JsonObject layout,
                            double texWidth, double texHeight, double shade, Texture texture, boolean doubleSided, boolean inverted) { }
        /** Decoded texture pixels. */
        private record Texture(int[] argb, int width, int height) { }
        /** A node's frame in head space: rotation matrix (row-major 3x3) and origin. */
        private record Frame(double[] rotation, double[] origin) { }
        /** A base node attachments hook onto: its own frame, and the frame its children hang from. */
        private record Anchor(Frame node, Frame children) { }

        // Face key -> origin corner signs, a-axis, b-axis (as seen from outside), texture axes.
        private static final String[] KEYS = {"front", "back", "left", "right", "top", "bottom"};
        private static final double[][] SIGN = {{-1, 1, 1}, {1, 1, -1}, {1, 1, 1}, {-1, 1, -1}, {-1, 1, -1}, {-1, -1, 1}};
        private static final double[][] AXIS_A = {{1, 0, 0}, {-1, 0, 0}, {0, 0, -1}, {0, 0, 1}, {1, 0, 0}, {1, 0, 0}};
        private static final double[][] AXIS_B = {{0, -1, 0}, {0, -1, 0}, {0, -1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        private static final int[][] TEX_AXES = {{0, 1}, {0, 1}, {2, 1}, {2, 1}, {0, 2}, {0, 2}};
        private static final double[] SHADE = {1.0, 0.7, 0.82, 0.82, 0.93, 0.6};
        private static final double[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        private static final int FACE_LIMIT = 4096;
        /** Depth difference (model units) treated as the same plane: the later face wins. */
        private static final double DEPTH_TIE = 0.05;

        /** Three-quarter head view: turned 30 degrees (facing left, like Hytale's portraits) and seen slightly from above. */
        static final double HEAD_YAW = Math.toRadians(-30), HEAD_PITCH = Math.toRadians(12);
        /** Full side view used for long, thin heads (fish, eels): the whole model facing left. */
        static final double SIDE_YAW = Math.toRadians(-90), SIDE_PITCH = Math.toRadians(8);
        /** A head view thinner than this (short side / long side) is replaced by the side view. */
        static final double THIN_HEAD = 0.5;
        /** A legless creature whose side view is at least this much wider than tall is drawn side-on. */
        static final double LONG_BODY = 1.2;

        /**
         * Draws a creature's face from its model, or its side view for long legless bodies (fish,
         * eels, snakes). Null when the model or texture can't be read or nothing usable is drawn.
         */
        static BufferedImage render(Source source) {
            if (source.model() == null || source.texture() == null) return null;
            JsonObject model = readJson(source.model());
            Texture texture = readTexture(source.texture());
            if (model == null || texture == null) return null;
            JsonArray nodes = model.getAsJsonArray("nodes");
            // Fish, eels, whales and snakes have no legs and are known by their outline, not their
            // face (a fish head from the front is a thin block), so long legless bodies go side-on.
            BufferedImage side = null;
            if (!hasLegs(nodes, 0)) {
                side = render(source, null, nodes, texture, SIDE_YAW, SIDE_PITCH);
                int[] box = side == null ? null : DapperMapUtil.opaqueBounds(side, 16);
                if (box != null && box[2] - box[0] >= LONG_BODY * (box[3] - box[1])) return side;
            }
            JsonObject head = findHead(nodes, 0);
            if (head != null) {
                BufferedImage face = render(source, head, null, texture, HEAD_YAW, HEAD_PITCH);
                int[] box = face == null ? null : DapperMapUtil.opaqueBounds(face, 16);
                if (box != null && Math.min(box[2] - box[0], box[3] - box[1])
                        >= THIN_HEAD * Math.max(box[2] - box[0], box[3] - box[1])) return face;
            }
            // No head node, or a head that is a thin sliver: show the whole creature side-on.
            return side != null ? side : render(source, null, nodes, texture, SIDE_YAW, SIDE_PITCH);
        }

        /** True if any drawn node is a leg part (Hytale and most mods name them Thigh/Calf/Leg/Foot). */
        private static boolean hasLegs(JsonArray nodes, int depth) {
            if (nodes == null || depth > 64) return false;
            for (JsonElement element : nodes) {
                if (!element.isJsonObject()) continue;
                JsonObject node = element.getAsJsonObject();
                String name = jsonString(node.get("name"));
                JsonObject shape = jsonObject(node.get("shape"));
                String type = shape == null ? null : jsonString(shape.get("type"));
                if (name != null && ("box".equals(type) || "quad".equals(type))) {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (lower.contains("leg") || lower.contains("thigh") || lower.contains("calf")
                            || lower.contains("foot") || lower.contains("feet")) return true;
                }
                if (hasLegs(node.getAsJsonArray("children"), depth + 1)) return true;
            }
            return false;
        }

        /** Renders one head subtree, or all root nodes, plus matching attachments, from the given view. */
        static BufferedImage render(Source source, JsonObject head, JsonArray roots, Texture texture, double yaw, double pitch) {
            List<Face> faces = new ArrayList<>();
            Map<String, Anchor> frames = new HashMap<>();
            Frame origin = new Frame(IDENTITY, new double[3]);
            if (head != null) {
                // The head's own pose is ignored so it always faces the camera the same way.
                collect(head, origin, texture, faces, frames, 0);
            } else if (roots != null) {
                // Whole model: root nodes keep their own position and rotation.
                for (JsonElement element : roots) {
                    if (!element.isJsonObject()) continue;
                    JsonObject root = element.getAsJsonObject();
                    collect(root, child(origin, root), texture, faces, frames, 0);
                }
            }

            // Attachments hook onto head nodes of the same name. Small parts (eyes, hair, hats)
            // match at their root; full-body overlays (e.g. a mod's coat or eye layer drawn as
            // the whole model again with another texture) match deeper, at their own "Head".
            // Faces are added in attachment order, so later layers draw over earlier ones.
            String headName = head != null ? jsonString(head.get("name")) : "Head";
            for (Attachment attachment : source.attachments()) {
                if (faces.size() >= FACE_LIMIT) break;
                boolean headOnly = attachment.model() != null && attachment.model().startsWith(HEAD_ONLY);
                JsonObject part = readJson(headOnly ? attachment.model().substring(HEAD_ONLY.length()) : attachment.model());
                if (part == null || !part.has("nodes")) continue;
                Texture partTexture = attachment.texture() == null ? texture : readTexture(attachment.texture());
                if (partTexture == null) continue;
                if (headOnly) {
                    // Texture-only skin part (e.g. a face): painted on the head box alone.
                    JsonObject node = findNamed(part.getAsJsonArray("nodes"), headName, 0);
                    Anchor anchor = frames.get(headName);
                    JsonObject shape = node == null ? null : jsonObject(node.get("shape"));
                    if (anchor != null && shape != null && !Boolean.FALSE.equals(jsonBool(shape.get("visible"))))
                        addShape(shape, anchor.node(), partTexture, faces);
                } else {
                    attach(part.getAsJsonArray("nodes"), frames, partTexture, faces, 0);
                }
            }
            return rasterise(view(faces, yaw, pitch));
        }

        /** Turns every face by the camera angle: yaw about the vertical axis, then pitch. */
        private static List<Face> view(List<Face> faces, double yaw, double pitch) {
            double cosYaw = Math.cos(yaw), sinYaw = Math.sin(yaw), cosPitch = Math.cos(pitch), sinPitch = Math.sin(pitch);
            double[] rotation = multiply(new double[]{1, 0, 0, 0, cosPitch, -sinPitch, 0, sinPitch, cosPitch}, new double[]{cosYaw, 0, sinYaw, 0, 1, 0, -sinYaw, 0, cosYaw});
            List<Face> turned = new ArrayList<>(faces.size());
            for (Face face : faces)
                turned.add(new Face(apply(rotation, face.origin()), apply(rotation, face.a()), apply(rotation, face.b()), face.layout(),
                        face.texWidth(), face.texHeight(), face.shade(), face.texture(), face.doubleSided(), face.inverted()));
            return turned;
        }

        /** A child node's frame: its parent's frame moved by its position and turned by its rotation. */
        private static Frame child(Frame parent, JsonObject node) {
            double[] position = vector(node.get("position"), 0);
            JsonObject orientation = jsonObject(node.get("orientation"));
            double[] rotation = orientation == null ? IDENTITY : quaternion(jsonNumber(orientation.get("w"), 1), jsonNumber(orientation.get("x"), 0),
                    jsonNumber(orientation.get("y"), 0), jsonNumber(orientation.get("z"), 0));
            return new Frame(multiply(parent.rotation(), rotation), add(parent.origin(), apply(parent.rotation(), position)));
        }

        /**
         * Renders each attachment node whose name matches a head node, searching down the tree.
         * A matched node stands in for the base model's node of that name: its own position and
         * offset give way to the base node's, so its children hang off the base node exactly as
         * the base node's own children do (e.g. a haircut's "Head" root carries an authoring
         * offset that the game ignores once the hair is on the player's head).
         */
        private static void attach(JsonArray nodes, Map<String, Anchor> frames, Texture texture, List<Face> faces, int depth) {
            if (nodes == null || depth > 64) return;
            for (JsonElement element : nodes) {
                if (!element.isJsonObject()) continue;
                JsonObject node = element.getAsJsonObject();
                Anchor anchor = frames.get(jsonString(node.get("name")));
                if (anchor == null) {
                    attach(node.getAsJsonArray("children"), frames, texture, faces, depth + 1);
                    continue;
                }
                JsonObject shape = jsonObject(node.get("shape"));
                if (shape != null && !Boolean.FALSE.equals(jsonBool(shape.get("visible")))) addShape(shape, anchor.node(), texture, faces);
                JsonArray children = node.getAsJsonArray("children");
                if (children == null) continue;
                for (JsonElement childElement : children) {
                    if (!childElement.isJsonObject()) continue;
                    JsonObject child = childElement.getAsJsonObject();
                    collect(child, child(anchor.children(), child), texture, faces, null, 1);
                }
            }
        }

        /** Depth-first search for the first node with this name. */
        private static JsonObject findNamed(JsonArray nodes, String name, int depth) {
            if (nodes == null || name == null || depth > 64) return null;
            for (JsonElement element : nodes) {
                if (!element.isJsonObject()) continue;
                JsonObject node = element.getAsJsonObject();
                if (name.equals(jsonString(node.get("name")))) return node;
                JsonObject found = findNamed(node.getAsJsonArray("children"), name, depth + 1);
                if (found != null) return found;
            }
            return null;
        }

        /** Depth-first search for the first Head/Skull node. */
        private static JsonObject findHead(JsonArray nodes, int depth) {
            if (nodes == null || depth > 64) return null;
            for (JsonElement element : nodes) {
                if (!element.isJsonObject()) continue;
                JsonObject node = element.getAsJsonObject();
                String name = jsonString(node.get("name"));
                if ("head".equalsIgnoreCase(name) || "skull".equalsIgnoreCase(name)) return node;
            }
            for (JsonElement element : nodes) {
                if (!element.isJsonObject()) continue;
                JsonObject found = findHead(element.getAsJsonObject().getAsJsonArray("children"), depth + 1);
                if (found != null) return found;
            }
            return null;
        }

        /**
         * Adds a node's faces (in the given frame) and recurses into its children. A node's shape
         * offset also moves its children: they are placed relative to the shape, not the pivot
         * (the Player head box sits 20 units above its pivot, and its eyelids, mouth, eye and ear
         * anchors are all positioned from the box).
         */
        private static void collect(JsonObject node, Frame frame, Texture texture, List<Face> faces,
                                    Map<String, Anchor> frames, int depth) {
            if (depth > 64 || faces.size() >= FACE_LIMIT) return;
            JsonObject shape = jsonObject(node.get("shape"));
            Frame inner = carry(frame, shape);
            if (frames != null) frames.putIfAbsent(jsonString(node.get("name")), new Anchor(frame, inner));
            if (shape != null && !Boolean.FALSE.equals(jsonBool(shape.get("visible")))) addShape(shape, frame, texture, faces);
            JsonArray children = node.getAsJsonArray("children");
            if (children == null) return;
            for (JsonElement element : children) {
                if (!element.isJsonObject()) continue;
                JsonObject child = element.getAsJsonObject();
                collect(child, child(inner, child), texture, faces, frames, depth + 1);
            }
        }

        /** The frame a node's children hang from: the node's frame moved by its shape offset. */
        private static Frame carry(Frame frame, JsonObject shape) {
            if (shape == null || shape.get("offset") == null) return frame;
            double[] offset = vector(shape.get("offset"), 0);
            if (offset[0] == 0 && offset[1] == 0 && offset[2] == 0) return frame;
            return new Frame(frame.rotation(), add(frame.origin(), apply(frame.rotation(), offset)));
        }

        /** Converts a box or quad shape into textured faces. */
        private static void addShape(JsonObject shape, Frame frame, Texture texture, List<Face> faces) {
            String type = jsonString(shape.get("type"));
            boolean box = "box".equals(type);
            if (!box && !"quad".equals(type)) return;
            JsonObject settings = jsonObject(shape.get("settings"));
            JsonObject layouts = jsonObject(shape.get("textureLayout"));
            if (settings == null || layouts == null) return;
            double[] size = vector(settings.get("size"), 0);
            double[] stretch = vector(shape.get("stretch"), 1);
            double[] offset = vector(shape.get("offset"), 0);
            boolean doubleSided = Boolean.TRUE.equals(jsonBool(shape.get("doubleSided")));
            if (box) {
                // A negative stretch mirrors the box (e.g. a left ear made from the right one). The
                // corners below are mirrored with it, which turns every face inside-out, so an odd
                // number of mirrored axes flips which side of each face is the outside.
                boolean inverted = stretch[0] * stretch[1] * stretch[2] < 0;
                double[] half = {size[0] * stretch[0] / 2, size[1] * stretch[1] / 2, size[2] * stretch[2] / 2};
                for (int side = 0; side < KEYS.length; side++) {
                    JsonObject layout = jsonObject(layouts.get(KEYS[side]));
                    if (layout == null) continue;
                    double[] corner = new double[3], edgeA = new double[3], edgeB = new double[3];
                    for (int i = 0; i < 3; i++) {
                        corner[i] = offset[i] + SIGN[side][i] * half[i];
                        edgeA[i] = AXIS_A[side][i] * 2 * half[i];
                        edgeB[i] = AXIS_B[side][i] * 2 * half[i];
                    }
                    faces.add(face(frame, corner, edgeA, edgeB, layout, size[TEX_AXES[side][0]], size[TEX_AXES[side][1]], SHADE[side], texture, doubleSided, inverted));
                }
            } else {
                // A quad is one face in the plane through its offset, facing its normal.
                int side = switch (String.valueOf(jsonString(settings.get("normal")))) {
                    case "-Z" -> 1; case "+X" -> 2; case "-X" -> 3; case "+Y" -> 4; case "-Y" -> 5; default -> 0;
                };
                JsonObject layout = jsonObject(layouts.get("front"));
                if (layout == null) layout = jsonObject(layouts.get(KEYS[side]));
                if (layout == null) return;
                double lengthA = size[0] * stretch[axisOf(AXIS_A[side])], lengthB = size[1] * stretch[axisOf(AXIS_B[side])];
                double[] corner = new double[3], edgeA = new double[3], edgeB = new double[3];
                for (int i = 0; i < 3; i++) {
                    edgeA[i] = AXIS_A[side][i] * lengthA;
                    edgeB[i] = AXIS_B[side][i] * lengthB;
                    corner[i] = offset[i] - edgeA[i] / 2 - edgeB[i] / 2;
                }
                // Only the two in-plane stretches move a quad's corners, so only they can mirror it.
                boolean inverted = stretch[axisOf(AXIS_A[side])] * stretch[axisOf(AXIS_B[side])] < 0;
                faces.add(face(frame, corner, edgeA, edgeB, layout, size[0], size[1], SHADE[side], texture, doubleSided, inverted));
            }
        }

        /** Moves a face from its own node's space into head space. */
        private static Face face(Frame frame, double[] corner, double[] edgeA, double[] edgeB, JsonObject layout,
                                 double texWidth, double texHeight, double shade, Texture texture, boolean doubleSided, boolean inverted) {
            return new Face(add(frame.origin(), apply(frame.rotation(), corner)), apply(frame.rotation(), edgeA),
                    apply(frame.rotation(), edgeB), layout, texWidth, texHeight, shade, texture, doubleSided, inverted);
        }

        private static int axisOf(double[] direction) {
            return direction[0] != 0 ? 0 : direction[1] != 0 ? 1 : 2;
        }

        /** Draws camera-facing faces (camera on +Z looking back at the face) into a square raster. */
        private static BufferedImage rasterise(List<Face> faces) {
            List<Face> visible = new ArrayList<>();
            double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (Face face : faces) {
                // Outward normal is b x a; keep faces turned towards the camera.
                double normalZ = face.b()[0] * face.a()[1] - face.b()[1] * face.a()[0];
                if (face.inverted()) normalZ = -normalZ; // Mirrored shape: its faces are wound the other way.
                if (normalZ <= 1e-6 && !face.doubleSided()) continue;
                visible.add(face);
                for (int corner = 0; corner < 4; corner++) {
                    double x = face.origin()[0] + ((corner & 1) != 0 ? face.a()[0] : 0) + ((corner & 2) != 0 ? face.b()[0] : 0);
                    double y = -(face.origin()[1] + ((corner & 1) != 0 ? face.a()[1] : 0) + ((corner & 2) != 0 ? face.b()[1] : 0));
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                }
            }
            double span = Math.max(maxX - minX, maxY - minY);
            if (visible.isEmpty() || !(span > 0.5)) return null;
            // No depth sort: a per-pixel depth buffer decides what is in front. Sorting whole faces
            // by their centres failed for layered shells (a player's hair just above the scalp:
            // the large head top could sort "nearer" and paint over the hair). Faces keep their
            // added order, so an overlay in the same plane (a face texture, an attachment layer)
            // still draws over the part before it.

            int size = FACE_RASTER;
            double scale = size * 0.96 / span, centreX = (minX + maxX) / 2, centreY = (minY + maxY) / 2;
            int[] pixels = new int[size * size];
            float[] depth = new float[size * size]; // Nearest drawn depth per pixel (larger = nearer the camera).
            Arrays.fill(depth, Float.NEGATIVE_INFINITY);
            for (Face face : visible) {
                // Screen-space parallelogram: p = origin + s*A + t*B, s and t in [0, 1).
                double originX = face.origin()[0], originY = -face.origin()[1];
                double edgeAX = face.a()[0], edgeAY = -face.a()[1], edgeBX = face.b()[0], edgeBY = -face.b()[1];
                double determinant = edgeAX * edgeBY - edgeBX * edgeAY;
                if (Math.abs(determinant) < 1e-9) continue;
                double[] cornerXs = {originX, originX + edgeAX, originX + edgeBX, originX + edgeAX + edgeBX}, cornerYs = {originY, originY + edgeAY, originY + edgeBY, originY + edgeAY + edgeBY};
                int firstX = Math.max(0, (int) Math.floor(toPixel(min(cornerXs), centreX, scale, size)));
                int lastX = Math.min(size - 1, (int) Math.ceil(toPixel(max(cornerXs), centreX, scale, size)));
                int firstY = Math.max(0, (int) Math.floor(toPixel(min(cornerYs), centreY, scale, size)));
                int lastY = Math.min(size - 1, (int) Math.ceil(toPixel(max(cornerYs), centreY, scale, size)));
                // Texture mapping, as the client does it (checked against every NPC model): the UV
                // offset is where the face's top-left corner lands. Mirroring reverses the face's
                // own axis, then the angle turns the texture rectangle clockwise about the offset,
                // so a mirrored or turned rectangle extends left/up from the offset, not right/down.
                // u = offsetU + s*textureWidth*uPerS + t*textureHeight*uPerT, and v the same way with
                // vPerS and vPerT. (uPerS, vPerS) and (uPerT, vPerT) are the face's two edge directions
                // in the texture.
                JsonObject mirror = jsonObject(face.layout().get("mirror"));
                int mirrorX = mirror != null && Boolean.TRUE.equals(jsonBool(mirror.get("x"))) ? -1 : 1;
                int mirrorY = mirror != null && Boolean.TRUE.equals(jsonBool(mirror.get("y"))) ? -1 : 1;
                int quarter = Math.floorMod((int) Math.round(jsonNumber(face.layout().get("angle"), 0) / 90.0), 4);
                // Edge directions (sx, 0) and (0, ty) turned clockwise by quarter turns (texture v points down).
                int uPerS, vPerS, uPerT, vPerT;
                switch (quarter) {
                    case 1 -> { uPerS = 0; vPerS = mirrorX; uPerT = -mirrorY; vPerT = 0; }
                    case 2 -> { uPerS = -mirrorX; vPerS = 0; uPerT = 0; vPerT = -mirrorY; }
                    case 3 -> { uPerS = 0; vPerS = -mirrorX; uPerT = mirrorY; vPerT = 0; }
                    default -> { uPerS = mirrorX; vPerS = 0; uPerT = 0; vPerT = mirrorY; }
                }
                double textureWidth = face.texWidth(), textureHeight = face.texHeight();
                JsonObject textureOffset = jsonObject(face.layout().get("offset"));
                double offsetU = textureOffset == null ? 0 : jsonNumber(textureOffset.get("x"), 0), offsetV = textureOffset == null ? 0 : jsonNumber(textureOffset.get("y"), 0);
                Texture texture = face.texture();
                for (int pixelY = firstY; pixelY <= lastY; pixelY++) {
                    double dy = (pixelY + 0.5 - size / 2.0) / scale + centreY - originY;
                    for (int pixelX = firstX; pixelX <= lastX; pixelX++) {
                        double dx = (pixelX + 0.5 - size / 2.0) / scale + centreX - originX;
                        double s = (dx * edgeBY - edgeBX * dy) / determinant, t = (edgeAX * dy - dx * edgeAY) / determinant;
                        if (s < 0 || s >= 1 || t < 0 || t >= 1) continue;
                        // Depth of this point on the face; skip it when something nearer is already drawn
                        // (DEPTH_TIE lets a later face in the same plane draw over an earlier one).
                        double z = face.origin()[2] + s * face.a()[2] + t * face.b()[2];
                        int pixelIndex = pixelY * size + pixelX;
                        if (z < depth[pixelIndex] - DEPTH_TIE) continue;
                        double alongWidth = s * textureWidth, alongHeight = t * textureHeight;
                        int textureX = (int) Math.floor(offsetU + alongWidth * uPerS + alongHeight * uPerT), textureY = (int) Math.floor(offsetV + alongWidth * vPerS + alongHeight * vPerT);
                        if (textureX < 0 || textureY < 0 || textureX >= texture.width() || textureY >= texture.height()) continue;
                        int argb = texture.argb()[textureY * texture.width() + textureX];
                        if ((argb >>> 24) < 128) continue; // Alpha cut-out, as in game.
                        pixels[pixelIndex] = 0xFF000000 | shade(argb, face.shade());
                        depth[pixelIndex] = (float) Math.max(depth[pixelIndex], z);
                    }
                }
            }
            // A face that is almost entirely see-through (e.g. a transparent base texture whose
            // real look comes from an attachment we could not apply) falls back to the next source.
            int drawn = 0;
            for (int pixel : pixels) if (pixel != 0) drawn++;
            if (drawn < MIN_FACE_COVERAGE * size * size) return null;
            BufferedImage image = DapperMapUtil.wrapArgb(pixels, size, size);
            return image;
        }

        /** Model units to a pixel position in the square icon. */
        private static double toPixel(double value, double centre, double scale, int size) {
            return (value - centre) * scale + size / 2.0;
        }

        /** A colour darkened by a face's fixed light level (no real lighting). */
        private static int shade(int argb, double factor) {
            int r = (int) (((argb >>> 16) & 0xFF) * factor), g = (int) (((argb >>> 8) & 0xFF) * factor), b = (int) ((argb & 0xFF) * factor);
            return (r << 16) | (g << 8) | b;
        }

        /** Reads a texture; a tinted reference (player skin parts) is coloured through its gradient. */
        private static Texture readTexture(String reference) {
            TextureRef ref = TextureRef.parse(reference);
            if (ref == null) return null;
            BufferedImage image = readImage(ref.path());
            if (image == null) return null;
            int width = image.getWidth(), height = image.getHeight();
            int[] argb = image.getRGB(0, 0, width, height, null, 0, width);
            if (ref.gradient() != null || ref.fallbackRgb() >= 0) tint(argb, ref);
            return new Texture(argb, width, height);
        }

        /**
         * Colours a greyscale texture the way the client does for skin parts: each grey level
         * picks its colour from the gradient image (dark end first). Pixels that are not grey
         * (painted details) keep their colour. Without a readable gradient, the part's base
         * colour is multiplied in instead, so the icon still has roughly the right colour.
         */
        private static void tint(int[] argb, TextureRef ref) {
            int[] ramp = gradientRamp(ref.gradient());
            int base = ref.fallbackRgb();
            if (ramp == null && base < 0) return;
            for (int i = 0; i < argb.length; i++) {
                int pixel = argb[i], alpha = pixel >>> 24;
                if (alpha == 0) continue;
                int r = (pixel >>> 16) & 0xFF, g = (pixel >>> 8) & 0xFF, b = pixel & 0xFF;
                if (Math.abs(r - g) > 2 || Math.abs(g - b) > 2) continue; // Not grey: left as drawn.
                int colour = ramp != null ? ramp[r]
                        : ((((base >>> 16) & 0xFF) * r / 255) << 16) | ((((base >>> 8) & 0xFF) * r / 255) << 8) | ((base & 0xFF) * r / 255);
                argb[i] = (alpha << 24) | (colour & 0xFFFFFF);
            }
        }

        /** 256 colours sampled along a gradient image's long side, or null when unreadable. */
        private static int[] gradientRamp(String path) {
            if (path == null) return null;
            BufferedImage image = readImage(path);
            if (image == null) return null;
            int width = image.getWidth(), height = image.getHeight();
            boolean horizontal = width >= height;
            int length = horizontal ? width : height;
            int[] ramp = new int[256];
            for (int level = 0; level < 256; level++) {
                int position = length <= 1 ? 0 : level * (length - 1) / 255;
                ramp[level] = horizontal ? image.getRGB(position, height / 2) : image.getRGB(width / 2, position);
            }
            return ramp;
        }

        /** A common asset parsed as a JSON object, or null when missing or unreadable. */
        private static JsonObject readJson(String path) {
            byte[] bytes = commonBytes(path);
            if (bytes == null) return null;
            try {
                JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
                return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        // Small vector helpers (row-major 3x3 matrices).
        private static double[] quaternion(double w, double x, double y, double z) {
            double length = Math.sqrt(w * w + x * x + y * y + z * z);
            if (length < 1e-9) return IDENTITY;
            w /= length; x /= length; y /= length; z /= length;
            return new double[]{1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
                    2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
                    2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)};
        }
        /** Matrix product: applies {@code right} first, then {@code left}. */
        private static double[] multiply(double[] left, double[] right) {
            double[] product = new double[9];
            for (int row = 0; row < 3; row++)
                for (int column = 0; column < 3; column++)
                    product[row * 3 + column] = left[row * 3] * right[column] + left[row * 3 + 1] * right[3 + column] + left[row * 3 + 2] * right[6 + column];
            return product;
        }
        /** Turns a vector by a matrix. */
        private static double[] apply(double[] matrix, double[] vector) {
            return new double[]{matrix[0] * vector[0] + matrix[1] * vector[1] + matrix[2] * vector[2],
                    matrix[3] * vector[0] + matrix[4] * vector[1] + matrix[5] * vector[2], matrix[6] * vector[0] + matrix[7] * vector[1] + matrix[8] * vector[2]};
        }
        private static double[] add(double[] a, double[] b) {
            return new double[]{a[0] + b[0], a[1] + b[1], a[2] + b[2]};
        }
        private static double min(double[] values) { double r = values[0]; for (double v : values) r = Math.min(r, v); return r; }
        private static double max(double[] values) { double r = values[0]; for (double v : values) r = Math.max(r, v); return r; }

        /** Reads {"x", "y", "z"}; {@code fallback} fills in missing numbers. */
        private static double[] vector(JsonElement element, double fallback) {
            JsonObject object = jsonObject(element);
            return object == null ? new double[]{fallback, fallback, fallback}
                    : new double[]{jsonNumber(object.get("x"), fallback), jsonNumber(object.get("y"), fallback), jsonNumber(object.get("z"), fallback)};
        }
    }

    // ---------------------------------------------------------------------------------
    // Asset and image helpers (JSON helpers: DapperMapUtil)
    // ---------------------------------------------------------------------------------

    /** Bytes of a Hytale common asset (including mod-pack assets). Bounded wait; render pool only. */
    static byte[] commonBytes(String path) {
        String name = commonName(path);
        try {
            return name == null ? null : DapperMapUtil.commonAssetBytes(name, LOAD_TIMEOUT_MS);
        } catch (TimeoutException slow) {
            LOADED_SLOWLY.set(true);
            return null;
        }
    }

    /** Common asset name for a model/texture path, or null for none or an unsafe path. */
    static String commonName(String path) {
        String name = DapperMapUtil.cleanAssetPath(path);
        // Common asset names are relative to the Common folder; tolerate a leading "Common/".
        if (name != null && name.startsWith("Common/")) name = name.substring("Common/".length());
        return name;
    }

    /** A common asset decoded as an image; null when missing, unreadable or over 4096 pixels a side. */
    static BufferedImage readImage(String path) {
        byte[] bytes = commonBytes(path);
        if (bytes == null) return null;
        BufferedImage image = DapperMapUtil.decodeImage(bytes);
        return image == null || image.getWidth() > 4096 || image.getHeight() > 4096 ? null : image;
    }

    /** Area-averaged downscale via successive halving, then a final bilinear step. */
    private static BufferedImage scale(BufferedImage source, int size) {
        BufferedImage current = source;
        while (current.getWidth() / 2 >= size) current = resize(current, current.getWidth() / 2);
        return current.getWidth() == size ? current : resize(current, size);
    }

    /** One smooth (bilinear) resize to a square. */
    private static BufferedImage resize(BufferedImage source, int size) {
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, size, size, null);
        } finally {
            g.dispose();
        }
        return out;
    }
}
