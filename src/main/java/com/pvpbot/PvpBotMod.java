package com.pvpbot;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.text.Normalizer;
import java.util.*;

public class PvpBotMod implements ModInitializer {
    public static final String TAG = "pvpbot";
    public static final String OWNER_PREFIX = "pvpbot_o_";
    public static final String TYPE_PREFIX = "pvpbot_t_";
    public static final String DIFF_PREFIX = "pvpbot_d_";
    static final List<String> TIPOS = List.of(
        "mace", "spearmace", "crystal", "anchor", "sword", "axe", "elytramace", "uhc", "kit");

    static class BotConfig {
        String skin = "";
        boolean parado = false;
        /** Kit personalizado por tipo (se nao existir, usa o kit padrao do tipo). */
        Map<String, ItemStack[]> kits = new HashMap<>();
    }

    private static final Map<UUID, BotConfig> CONFIGS = new HashMap<>();
    private static final Map<UUID, Double> PEAK = new HashMap<>();
    private static final Map<UUID, BotState> STATES = new HashMap<>();

    /** Estado interno de cada bot (movimento suave, reacao, cooldowns, troca de slot, escudo). */
    static class BotState {
        Vec3 mv = Vec3.ZERO;
        final ArrayDeque<Vec3> hist = new ArrayDeque<>();
        int strafeDir = 1, strafeUntil = 0, pauseUntil = 0, backoffUntil = 0;
        int nextAttack = 0, nextBlast = 0, nextLaunch = 0;
        boolean planCrit = true;
        // lanca + mace (troca de slot)
        boolean flying = false;
        int launchTick = 0;
        ItemStack spearStack, maceStack, swapTo;
        int swapAt = 0;
        // escudo
        int raiseAt = -1, blockUntil = 0, nextBlockCheck = 0;
    }

    /** Parametros de cada dificuldade. */
    private record Diff(double speed, double sprint, float turn, int delay, double hitChance,
                        int cdMin, int cdMax, double reach, double jumpChance, boolean pauses,
                        boolean sprintJump, int strafeMin, int strafeMax, double strafe,
                        double backoff, int blastCd, int launchCd, double aimNoise,
                        double blockChance, int blockReact, int swapDelay, double swapMistake) {}

    // facil: joga mal, reage devagar, erra, hesita, bloqueia pouco e troca de slot atrasado/esquece
    private static final Diff EASY = new Diff(0.15, 0.17, 9f, 8, 0.60, 17, 24, 2.7, 0.20,
        true, false, 24, 70, 0.30, 0.0, 80, 90, 6.0, 0.25, 9, 8, 0.30);
    // medio: acerta mais, strafe moderado, bloqueia metade das vezes
    private static final Diff MEDIUM = new Diff(0.20, 0.23, 22f, 4, 0.82, 12, 16, 3.0, 0.55,
        false, true, 14, 40, 0.60, 0.30, 45, 55, 3.0, 0.55, 5, 4, 0.10);
    // dificil: sem erro, reacao rapida, bloqueia quase sempre, troca de slot perfeita
    private static final Diff HARD = new Diff(0.22, 0.27, 48f, 2, 1.0, 11, 13, 3.0, 0.95,
        false, true, 8, 34, 0.85, 0.55, 30, 30, 0.8, 0.90, 2, 2, 0.0);

    private static Diff diffOf(String d) {
        return switch (d) { case "easy" -> EASY; case "hard" -> HARD; default -> MEDIUM; };
    }

    private static String normalizeDif(String raw) {
        String t = Normalizer.normalize(raw.toLowerCase(), Normalizer.Form.NFD)
            .replaceAll("\\p{M}", "").replaceAll("[^a-z]", "");
        return switch (t) {
            case "facil", "easy", "esy", "ez" -> "easy";
            case "medio", "medium", "normal", "med" -> "medium";
            case "dificil", "hard" -> "hard";
            default -> null;
        };
    }

    private static CompletableFuture<Suggestions> suggestTipoDif(SuggestionsBuilder b) {
        String rem = b.getRemaining();
        int sp = rem.lastIndexOf(' ');
        if (sp < 0) return SharedSuggestionProvider.suggest(TIPOS, b);
        return SharedSuggestionProvider.suggest(List.of("facil", "medio", "dificil"),
            b.createOffset(b.getStart() + sp + 1));
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, env) -> {
            dispatcher.register(Commands.literal("pvpbot")
                .then(Commands.literal("spawn")
                    .executes(ctx -> spawn(ctx.getSource(), "", ""))
                    .then(Commands.argument("nick", StringArgumentType.word())
                        .executes(ctx -> spawn(ctx.getSource(),
                            StringArgumentType.getString(ctx, "nick"), ""))
                        .then(Commands.argument("tipo", StringArgumentType.greedyString())
                            .suggests((c, b) -> suggestTipoDif(b))
                            .executes(ctx -> spawn(ctx.getSource(),
                                StringArgumentType.getString(ctx, "nick"),
                                StringArgumentType.getString(ctx, "tipo"))))))
                .then(Commands.literal("clear").executes(ctx -> clear(ctx.getSource()))));
            dispatcher.register(confRoot("confbot"));
            dispatcher.register(confRoot("confBOT"));
        });
        ServerTickEvents.END_WORLD_TICK.register(this::tickBots);
    }

    // ------------------------------------------------------------ /confBOT

    private LiteralArgumentBuilder<CommandSourceStack> confRoot(String name) {
        return Commands.literal(name)
            .then(Commands.literal("skin")
                .then(Commands.argument("nome", StringArgumentType.word()).executes(ctx -> {
                    String n = StringArgumentType.getString(ctx, "nome").replaceAll("[^A-Za-z0-9_]", "");
                    cfgOf(ctx.getSource().getPlayerOrException()).skin = n;
                    ctx.getSource().sendSuccess(() -> Component.literal("Skin do bot: " + n), false);
                    return 1;
                })))
            .then(Commands.literal("kit")
                .executes(ctx -> openKit(ctx.getSource(), "kit", false))
                .then(Commands.argument("tipo", StringArgumentType.greedyString())
                    .suggests((c, b) -> SharedSuggestionProvider.suggest(TIPOS, b))
                    .executes(ctx -> {
                        String raw = StringArgumentType.getString(ctx, "tipo").trim();
                        boolean reset = false;
                        String low = raw.toLowerCase();
                        for (String w : List.of(" resetar", " padrao", " padrão")) {
                            if (low.endsWith(w)) {
                                reset = true;
                                raw = raw.substring(0, raw.length() - w.length());
                                break;
                            }
                        }
                        String tipo = normalizeTipo(raw);
                        if (tipo == null || tipo.isEmpty()) {
                            ctx.getSource().sendFailure(Component.literal(
                                "Tipo invalido. Use: " + String.join(", ", TIPOS)));
                            return 0;
                        }
                        return openKit(ctx.getSource(), tipo, reset);
                    })))
            .then(Commands.literal("parado")
                .then(Commands.argument("valor", StringArgumentType.word())
                    .suggests((c, b) -> SharedSuggestionProvider.suggest(List.of("sim", "nao"), b))
                    .executes(ctx -> {
                        String s = StringArgumentType.getString(ctx, "valor").toLowerCase();
                        boolean v;
                        if (s.equals("sim") || s.equals("s")) v = true;
                        else if (s.equals("nao") || s.equals("não") || s.equals("n")) v = false;
                        else {
                            ctx.getSource().sendFailure(Component.literal("Use: sim ou nao"));
                            return 0;
                        }
                        cfgOf(ctx.getSource().getPlayerOrException()).parado = v;
                        ctx.getSource().sendSuccess(
                            () -> Component.literal("Bot parado: " + (v ? "sim" : "nao")), false);
                        return 1;
                    })));
    }

    private static BotConfig cfgOf(ServerPlayer p) {
        return CONFIGS.computeIfAbsent(p.getUUID(), k -> new BotConfig());
    }

    private int openKit(CommandSourceStack src, String tipo, boolean reset) throws CommandSyntaxException {
        ServerPlayer player = src.getPlayerOrException();
        BotConfig cfg = cfgOf(player);
        ServerLevel level = (ServerLevel) player.level();

        if (reset) {
            cfg.kits.remove(tipo);
            src.sendSuccess(() -> Component.literal("Kit " + tipo + " voltou ao padrao."), false);
            return 1;
        }

        ItemStack[] kit = cfg.kits.get(tipo);
        if (kit == null || isEmpty(kit)) kit = defaultKit(tipo, level);

        SimpleContainer c = new SimpleContainer(54);
        for (int i = 0; i < 54; i++) c.setItem(i, kit[i].copy());
        c.addListener(cont -> {
            ItemStack[] saved = new ItemStack[54];
            for (int i = 0; i < 54; i++) saved[i] = cont.getItem(i).copy();
            cfg.kits.put(tipo, saved);
        });
        player.openMenu(new SimpleMenuProvider(
            (id, inv, p) -> ChestMenu.sixRows(id, inv, c), Component.literal("Kit: " + tipo)));
        return 1;
    }

    private static boolean isEmpty(ItemStack[] kit) {
        for (ItemStack s : kit) if (!s.isEmpty()) return false;
        return true;
    }

    // ------------------------------------------------------------ spawn / clear

    private static String normalizeTipo(String raw) {
        String t = Normalizer.normalize(raw.toLowerCase(), Normalizer.Form.NFD)
            .replaceAll("\\p{M}", "").replaceAll("[^a-z]", "");
        if (t.isEmpty()) return "";
        if (t.contains("uhc")) return "uhc";
        if (t.contains("elytra")) return "elytramace";
        if (t.contains("spea") || t.contains("spae")) return t.contains("mace") ? "spearmace" : "spearmace";
        if (t.contains("mace") || t.contains("maca")) return "mace";
        if (t.contains("crystal") || t.contains("cristal")) return "crystal";
        if (t.contains("anchor") || t.contains("ancora")) return "anchor";
        if (t.contains("sword") || t.contains("espada")) return "sword";
        if (t.contains("axe") || t.contains("machado")) return "axe";
        if (t.equals("kit")) return "kit";
        return null;
    }

    private int spawn(CommandSourceStack src, String nickRaw, String tipoRaw) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        BotConfig cfg = cfgOf(p);
        ServerLevel level = src.getLevel();

        String dif = "medium";
        String restTipo = tipoRaw.trim();
        int lastSp = restTipo.lastIndexOf(' ');
        String lastTok = lastSp >= 0 ? restTipo.substring(lastSp + 1) : restTipo;
        String d = normalizeDif(lastTok);
        if (d != null) {
            dif = d;
            restTipo = lastSp >= 0 ? restTipo.substring(0, lastSp) : "";
        }
        String tipo = normalizeTipo(restTipo);
        if (tipo == null) {
            src.sendFailure(Component.literal("Tipo invalido. Use: " + String.join(", ", TIPOS)));
            return 0;
        }
        if (tipo.isEmpty()) tipo = "kit";

        String nick = nickRaw.replaceAll("[^A-Za-z0-9_]", "");
        if (nick.length() > 16) nick = nick.substring(0, 16);
        String skin = nick.isEmpty() ? cfg.skin : nick;
        String name = !nick.isEmpty() ? nick : (!cfg.skin.isEmpty() ? cfg.skin : "PvP Bot");

        Vec3 pos = p.position().add(p.getLookAngle().multiply(4, 0, 4));
        String profile = skin.isEmpty() ? "" : ",profile:{name:\"" + skin + "\"}";
        String tags = String.format(Locale.ROOT,
            "Tags:[\"%s\",\"%s%s\",\"%s%s\",\"%s%s\",\"pvpbot_new\"]",
            TAG, OWNER_PREFIX, p.getUUID(), TYPE_PREFIX, tipo, DIFF_PREFIX, dif);
        String base = String.format(Locale.ROOT,
            "%s,CustomNameVisible:1b,CustomName:{text:\"%s\"},Rotation:[%.1ff,0.0f]",
            tags, name, p.getYRot() + 180f);
        // tenta o NBT completo; se esta versao recusar algum campo, tenta versoes mais simples
        String[] variants = {
            "{" + base + ",Invulnerable:0b,hide_description:1b" + profile + "}",
            "{" + base + ",Invulnerable:0b}",
            "{" + tags + "}"
        };

        MinecraftServer server = src.getServer();
        List<LivingEntity> found = new ArrayList<>();
        for (String v : variants) {
            String cmd = String.format(Locale.ROOT, "summon minecraft:mannequin %.2f %.2f %.2f %s",
                pos.x, pos.y, pos.z, v);
            server.getCommands().performPrefixedCommand(
                server.createCommandSourceStack().withLevel(level).withSuppressedOutput(), cmd);
            for (var e : level.getEntities(EntityType.MANNEQUIN, m -> m.getTags().contains("pvpbot_new")))
                found.add(e);
            if (!found.isEmpty()) break;
        }
        if (found.isEmpty()) {
            src.sendFailure(Component.literal("Nao consegui criar o bot (summon mannequin falhou)."));
            return 0;
        }
        for (LivingEntity bot : found) {
            bot.removeTag("pvpbot_new");
            equip(bot, tipo, cfg, level);
        }
        final String t = tipo, n = name;
        final String dl = dif.equals("easy") ? "facil" : dif.equals("hard") ? "dificil" : "medio";
        src.sendSuccess(() -> Component.literal("Bot " + n + " criado (" + t + ", " + dl + ")"), false);
        return 1;
    }

    private static Item item(String path) {
        return BuiltInRegistries.ITEM.stream()
            .filter(i -> BuiltInRegistries.ITEM.getKey(i).getPath().equals(path))
            .findFirst().orElse(Items.AIR);
    }

    // ------------------------------------------------------------ kits padrao

    private static ItemStack ench(ServerLevel level, ItemStack stack,
                                  ResourceKey<Enchantment> key, int lvl) {
        var reg = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        stack.enchant(reg.getOrThrow(key), lvl);
        return stack;
    }

    /** Armadura com tudo no maximo (Protecao IV + extras de cada peca). */
    /** Aplica um encantamento pelo nome (ignora se nao existir nesta versao). */
    private static void enchByName(ServerLevel level, ItemStack stack, String name, int lvl) {
        var reg = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        reg.listElements().filter(h -> h.getRegisteredName().equals(name)).findFirst()
            .ifPresent(h -> stack.enchant(h, lvl));
    }

    private static ItemStack armorPiece(ServerLevel l, Item item) {
        ItemStack s = new ItemStack(item);
        ench(l, s, Enchantments.PROTECTION, 4);
        ench(l, s, Enchantments.UNBREAKING, 3);
        ench(l, s, Enchantments.MENDING, 1);
        String p = BuiltInRegistries.ITEM.getKey(item).getPath();
        if (p.endsWith("_helmet")) {
            ench(l, s, Enchantments.RESPIRATION, 3);
            ench(l, s, Enchantments.AQUA_AFFINITY, 1);
        } else if (p.endsWith("_chestplate")) {
            ench(l, s, Enchantments.THORNS, 3);
        } else if (p.endsWith("_leggings")) {
            ench(l, s, Enchantments.SWIFT_SNEAK, 3);
        } else if (p.endsWith("_boots")) {
            ench(l, s, Enchantments.FEATHER_FALLING, 4);
            ench(l, s, Enchantments.DEPTH_STRIDER, 3);
            ench(l, s, Enchantments.SOUL_SPEED, 3);
        }
        return s;
    }

    private static ItemStack bestSword(ServerLevel l, Item item) {
        ItemStack s = new ItemStack(item);
        ench(l, s, Enchantments.SHARPNESS, 5);
        ench(l, s, Enchantments.KNOCKBACK, 2);
        ench(l, s, Enchantments.FIRE_ASPECT, 2);
        ench(l, s, Enchantments.LOOTING, 3);
        ench(l, s, Enchantments.SWEEPING_EDGE, 3);
        ench(l, s, Enchantments.UNBREAKING, 3);
        ench(l, s, Enchantments.MENDING, 1);
        return s;
    }

    private static ItemStack bestAxe(ServerLevel l, Item item) {
        ItemStack s = new ItemStack(item);
        ench(l, s, Enchantments.SHARPNESS, 5);
        ench(l, s, Enchantments.EFFICIENCY, 5);
        ench(l, s, Enchantments.UNBREAKING, 3);
        ench(l, s, Enchantments.MENDING, 1);
        return s;
    }

    /** Lanca: Lunge e Remendo nao combinam, entao fica com Lunge III. */
    private static ItemStack bestSpear(ServerLevel l, Item item) {
        ItemStack s = new ItemStack(item);
        ench(l, s, Enchantments.SHARPNESS, 5);
        ench(l, s, Enchantments.KNOCKBACK, 2);
        ench(l, s, Enchantments.FIRE_ASPECT, 2);
        ench(l, s, Enchantments.LOOTING, 3);
        enchByName(l, s, "minecraft:lunge", 3);
        ench(l, s, Enchantments.UNBREAKING, 3);
        return s;
    }

    private static ItemStack bestBow(ServerLevel l) {
        ItemStack s = new ItemStack(Items.BOW);
        ench(l, s, Enchantments.POWER, 5);
        ench(l, s, Enchantments.PUNCH, 2);
        ench(l, s, Enchantments.FLAME, 1);
        ench(l, s, Enchantments.INFINITY, 1);
        ench(l, s, Enchantments.UNBREAKING, 3);
        return s;
    }

    private static ItemStack bestPickaxe(ServerLevel l) {
        ItemStack s = new ItemStack(Items.IRON_PICKAXE);
        ench(l, s, Enchantments.EFFICIENCY, 5);
        ench(l, s, Enchantments.FORTUNE, 3);
        ench(l, s, Enchantments.UNBREAKING, 3);
        ench(l, s, Enchantments.MENDING, 1);
        return s;
    }

    private static ItemStack bestShield(ServerLevel l) {
        ItemStack s = new ItemStack(Items.SHIELD);
        ench(l, s, Enchantments.UNBREAKING, 3);
        ench(l, s, Enchantments.MENDING, 1);
        return s;
    }

    private static ItemStack bestElytra(ServerLevel l) {
        ItemStack s = new ItemStack(Items.ELYTRA);
        ench(l, s, Enchantments.UNBREAKING, 3);
        ench(l, s, Enchantments.MENDING, 1);
        return s;
    }

    private static ItemStack weapon(ServerLevel l, Item item, ResourceKey<Enchantment> main, int lvl) {
        ItemStack s = new ItemStack(item);
        ench(l, s, main, lvl);
        ench(l, s, Enchantments.UNBREAKING, 3);
        ench(l, s, Enchantments.MENDING, 1);
        return s;
    }

    private static ItemStack maceItem(ServerLevel l, ResourceKey<Enchantment> main, i
