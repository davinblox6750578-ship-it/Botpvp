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

    private static ItemStack maceItem(ServerLevel l, ResourceKey<Enchantment> main, int lvl) {
        ItemStack m = weapon(l, Items.MACE, main, lvl);
        ench(l, m, Enchantments.WIND_BURST, 3);
        ench(l, m, Enchantments.FIRE_ASPECT, 2);
        return m;
    }

    /**
     * Kits padrao. sword, uhc, mace, spearmace e elytramace foram copiados dos prints do BawMC
     * (sem potions). crystal, anchor e axe ainda sao estimados.
     * O primeiro item de arma vai na mao principal e o primeiro de offhand na outra mao.
     */
    private static ItemStack[] defaultKit(String tipo, ServerLevel l) {
        List<ItemStack> k = new ArrayList<>();
        boolean diamond = false;     // armadura de diamante sem encantamento
        boolean chest = true;        // false = elytra no lugar do peitoral
        boolean carryElytra = false; // elytra no inventario (nao equipada)
        int extras = 1;              // 0 = nada, 1 = SMP (totem, gapples, teias, pearls), 2 = crystal/anchor
        Item spear = item("netherite_spear");
        if (spear == Items.AIR) spear = Items.NETHERITE_SWORD;

        switch (tipo) {
            case "sword" -> {
                diamond = true; extras = 0;
                k.add(bestSword(l, Items.DIAMOND_SWORD));
            }
            case "uhc" -> {
                diamond = true; extras = 0;
                k.add(bestSword(l, Items.DIAMOND_SWORD));
                k.add(bestAxe(l, Items.DIAMOND_AXE));
                k.add(bestShield(l));
                k.add(bestBow(l));
                k.add(bestPickaxe(l));
                k.add(new ItemStack(Items.ARROW, 6));
            }
            case "mace" -> {
                carryElytra = true;
                k.add(maceItem(l, Enchantments.DENSITY, 5));
                k.add(maceItem(l, Enchantments.BREACH, 4));
                k.add(new ItemStack(Items.TOTEM_OF_UNDYING));
                k.add(bestSword(l, Items.NETHERITE_SWORD));
                k.add(bestAxe(l, Items.NETHERITE_AXE));
                k.add(bestShield(l));
            }
            case "elytramace" -> {
                chest = false;
                k.add(maceItem(l, Enchantments.DENSITY, 5));
                k.add(maceItem(l, Enchantments.BREACH, 4));
                k.add(new ItemStack(Items.TOTEM_OF_UNDYING));
                k.add(bestSword(l, Items.NETHERITE_SWORD));
                k.add(bestAxe(l, Items.NETHERITE_AXE));
                k.add(bestShield(l));
                k.add(bestElytra(l));
            }
            case "spearmace" -> {
                chest = false; // elytra no lugar do peitoral: voa com a lanca e troca pra mace
                k.add(bestSpear(l, spear));
                k.add(maceItem(l, Enchantments.DENSITY, 5));
                k.add(bestShield(l));
                k.add(bestElytra(l));
                k.add(new ItemStack(Items.TOTEM_OF_UNDYING));
                k.add(bestSword(l, Items.NETHERITE_SWORD));
                k.add(bestAxe(l, Items.NETHERITE_AXE));
            }
            case "crystal" -> {
                extras = 2;
                k.add(bestSword(l, Items.NETHERITE_SWORD));
                k.add(new ItemStack(Items.END_CRYSTAL, 64));
                k.add(new ItemStack(Items.OBSIDIAN, 64));
                k.add(new ItemStack(Items.TOTEM_OF_UNDYING));
            }
            case "anchor" -> {
                extras = 2;
                k.add(bestSword(l, Items.NETHERITE_SWORD));
                k.add(new ItemStack(Items.RESPAWN_ANCHOR, 64));
                k.add(new ItemStack(Items.GLOWSTONE, 64));
                k.add(new ItemStack(Items.TOTEM_OF_UNDYING));
            }
            case "axe" -> {
                extras = 2;
                k.add(bestAxe(l, Items.NETHERITE_AXE));
                k.add(bestShield(l));
            }
            default -> { // kit
                extras = 2;
                k.add(bestSword(l, Items.NETHERITE_SWORD));
                k.add(bestShield(l));
            }
        }

        // armadura
        if (diamond) {
            k.add(armorPiece(l, Items.DIAMOND_HELMET));
            k.add(armorPiece(l, Items.DIAMOND_CHESTPLATE));
            k.add(armorPiece(l, Items.DIAMOND_LEGGINGS));
            k.add(armorPiece(l, Items.DIAMOND_BOOTS));
        } else {
            k.add(armorPiece(l, Items.NETHERITE_HELMET));
            if (chest) k.add(armorPiece(l, Items.NETHERITE_CHESTPLATE));
            k.add(armorPiece(l, Items.NETHERITE_LEGGINGS));
            k.add(armorPiece(l, Items.NETHERITE_BOOTS));
        }
        if (carryElytra) {
            k.add(bestElytra(l));
        }

        // extras
        if (extras == 1) {
            k.add(new ItemStack(Items.TOTEM_OF_UNDYING));
            k.add(new ItemStack(Items.GOLDEN_APPLE, 64));
            k.add(new ItemStack(Items.COBWEB, 64));
            for (int i = 0; i < 4; i++) k.add(new ItemStack(Items.ENDER_PEARL, 16));
        } else if (extras == 2) {
            k.add(new ItemStack(Items.ENCHANTED_GOLDEN_APPLE, 16));
            k.add(new ItemStack(Items.ENDER_PEARL, 16));
        }

        ItemStack[] out = new ItemStack[54];
        Arrays.fill(out, ItemStack.EMPTY);
        for (int i = 0; i < k.size() && i < 54; i++) out[i] = k.get(i);
        return out;
    }

    private static ItemStack findInKit(BotConfig cfg, String tipo, ServerLevel l, Item wanted) {
        ItemStack[] kit = cfg.kits.get(tipo);
        if (kit == null || isEmpty(kit)) kit = defaultKit(tipo, l);
        for (ItemStack st : kit) if (st.is(wanted)) return st.copy();
        return new ItemStack(wanted);
    }

    private void equip(LivingEntity bot, String tipo, BotConfig cfg, ServerLevel level) {
        ItemStack[] kit = cfg.kits.get(tipo);
        if (kit == null || isEmpty(kit)) kit = defaultKit(tipo, level);

        ItemStack firstOther = ItemStack.EMPTY;
        boolean weaponSet = false;
        for (ItemStack s : kit) {
            if (s.isEmpty()) continue;
            if (s.is(Items.SHIELD)) { // escudo sempre vai na mao secundaria (o bot bloqueia com ele)
                bot.setItemSlot(EquipmentSlot.OFFHAND, s.copy());
                continue;
            }
            if (s.is(Items.TOTEM_OF_UNDYING)
                    || s.is(Items.END_CRYSTAL) || s.is(Items.RESPAWN_ANCHOR)) {
                if (bot.getItemBySlot(EquipmentSlot.OFFHAND).isEmpty())
                    bot.setItemSlot(EquipmentSlot.OFFHAND, s.copy());
                continue;
            }
            EquipmentSlot slot = bot.getEquipmentSlotForItem(s);
            if (slot != EquipmentSlot.MAINHAND && slot != EquipmentSlot.OFFHAND) {
                if (bot.getItemBySlot(slot).isEmpty()) bot.setItemSlot(slot, s.copy());
                continue;
            }
            String path = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
            boolean weapon = path.endsWith("_sword") || path.endsWith("_axe")
                || path.equals("mace") || path.endsWith("_spear") || path.equals("trident");
            if (weapon && !weaponSet) {
                bot.setItemSlot(EquipmentSlot.MAINHAND, s.copy());
                weaponSet = true;
            } else if (firstOther.isEmpty()) firstOther = s;
        }
        if (!weaponSet && !firstOther.isEmpty())
            bot.setItemSlot(EquipmentSlot.MAINHAND, firstOther.copy());
    }

    private int clear(CommandSourceStack src) {
        int n = 0;
        for (ServerLevel level : src.getServer().getAllLevels())
            for (var e : level.getEntities(EntityType.MANNEQUIN, m -> m.getTags().contains(TAG))) {
                e.discard();
                n++;
            }
        final int total = n;
        src.sendSuccess(() -> Component.literal("Bots removidos: " + total), false);
        return n;
    }

    // ------------------------------------------------------------ IA do bot

    private static String tagValue(LivingEntity bot, String prefix) {
        for (String t : bot.getTags()) if (t.startsWith(prefix)) return t.substring(prefix.length());
        return "";
    }

    private static double weaponDamage(ItemStack s) {
        if (s.isEmpty()) return 1;
        String p = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
        if (p.equals("netherite_sword")) return 8;
        if (p.equals("diamond_sword")) return 7;
        if (p.equals("iron_sword")) return 6;
        if (p.equals("stone_sword")) return 5;
        if (p.endsWith("_sword")) return 4;
        if (p.equals("netherite_axe")) return 10;
        if (p.endsWith("_axe")) return (p.startsWith("wooden") || p.startsWith("golden")) ? 7 : 9;
        if (p.equals("mace")) return 6;
        if (p.endsWith("_spear")) return 5;
        if (p.equals("trident")) return 9;
        return 1;
    }

    /** Dano do mace conforme a altura da queda. */
    private static double smash(double fall) {
        double f = Math.max(0, fall);
        return 6 + Math.min(f, 3) * 4 + Math.max(0, Math.min(f, 8) - 3) * 2 + Math.max(0, f - 8);
    }

    private void tickBots(ServerLevel level) {
        for (var e : level.getEntities(EntityType.MANNEQUIN, m -> m.getTags().contains(TAG))) {
            LivingEntity bot = e;
            if (!bot.isAlive()) continue;

            UUID owner = null;
            try { owner = UUID.fromString(tagValue(bot, OWNER_PREFIX)); } catch (IllegalArgumentException ignored) {}
            BotConfig cfg = owner == null ? new BotConfig() : CONFIGS.getOrDefault(owner, new BotConfig());
            String tipo = tagValue(bot, TYPE_PREFIX);
            Diff dif = diffOf(tagValue(bot, DIFF_PREFIX));
            boolean elytra = tipo.equals("elytramace");
            boolean spearFly = tipo.equals("spearmace");
            boolean flyer = elytra || spearFly;

            Player target = owner == null ? null : level.getPlayerByUUID(owner);
            if (target == null || !target.isAlive() || target.isSpectator() || target.distanceTo(bot) > 64)
                target = level.getNearestPlayer(bot, 40);
            if (target == null || !target.isAlive() || target.isSpectator()) continue;

            UUID id = bot.getUUID();
            BotState st = STATES.computeIfAbsent(id, k -> new BotState());
            var rnd = bot.getRandom();
            int now = bot.tickCount;

            if (spearFly && st.spearStack == null) {
                st.spearStack = bot.getItemBySlot(EquipmentSlot.MAINHAND).copy();
                st.maceStack = findInKit(cfg, tipo, level, Items.MACE);
            }

            // --- reacao humana: o bot enxerga onde o alvo estava alguns ticks atras
            st.hist.addFirst(target.position());
            while (st.hist.size() > 12) st.hist.removeLast();
            Vec3 seen = null;
            int idx = 0;
            for (Vec3 v : st.hist) { if (idx++ == dif.delay()) { seen = v; break; } }
            if (seen == null) seen = st.hist.peekLast();

            double dx = seen.x - bot.getX();
            double dz = seen.z - bot.getZ();
            double dist = Math.hypot(dx, dz);
            if (dist < 0.001) continue;
            double nx = dx / dist, nz = dz / dist;
            double eyeDy = (seen.y + target.getEyeHeight()) - bot.getEyeY();

            // --- giro de cabeca natural: acelera, desacelera ao chegar e tem leve balanco (sem tremida)
            int ph = id.hashCode();
            float k = Math.min(0.6f, dif.turn() / 70f);
            float baseYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
            float wantYaw = baseYaw + (float) (Math.sin(now * 0.09 + (ph & 255)) * dif.aimNoise() * 0.5);
            float wantPitch = (float) -Math.toDegrees(Math.atan2(eyeDy, dist))
                + (float) (Math.cos(now * 0.07 + (ph & 127)) * dif.aimNoise() * 0.3);
            float dY = Mth.wrapDegrees(wantYaw - bot.getYRot());
            float yaw = bot.getYRot() + Mth.clamp(dY * k, -dif.turn(), dif.turn());
            float dP = Mth.wrapDegrees(wantPitch - bot.getXRot());
            float pitch = Mth.clamp(bot.getXRot()
                + Mth.clamp(dP * k, -dif.turn() / 2f, dif.turn() / 2f), -90f, 90f);
            bot.setYRot(yaw);       // o corpo acompanha sozinho (como num jogador de verdade)
            bot.setYHeadRot(yaw);
            bot.setXRot(pitch);

            // --- altura maxima do pulo (dano do mace)
            double y = bot.getY();
            if (bot.onGround()) PEAK.put(id, y); else PEAK.merge(id, y, Math::max);
            double fall = PEAK.getOrDefault(id, y) - y;
            if (flyer) bot.resetFallDistance();

            // --- geometria real (acertar depende de onde o alvo esta de verdade)
            double rdx = target.getX() - bot.getX();
            double rdz = target.getZ() - bot.getZ();
            double rdist = Math.hypot(rdx, rdz);
            double rdy = target.getEyeY() - bot.getEyeY();
            float realYaw = (float) (Math.toDegrees(Math.atan2(rdz, rdx)) - 90.0);
            double angErr = Math.abs(Mth.wrapDegrees(realYaw - yaw));

            // --- troca de slot pendente (lanca <-> mace)
            if (st.swapTo != null && now >= st.swapAt) {
                bot.setItemSlot(EquipmentSlot.MAINHAND, st.swapTo);
                st.swapTo = null;
            }
            ItemStack main = bot.getItemBySlot(EquipmentSlot.MAINHAND);
            boolean holdingMace = main.is(Items.MACE);
            boolean holdingSpear = BuiltInRegistries.ITEM.getKey(main.getItem()).getPath().endsWith("_spear");
            double reach = dif.reach() + ((elytra || holdingSpear) ? 0.5 : 0.0);

            // --- escudo: levanta quando o jogador bate, com tempo de reacao conforme a dificuldade
            if (bot.getItemBySlot(EquipmentSlot.OFFHAND).is(Items.SHIELD)) {
                if (!bot.isUsingItem() && st.raiseAt < 0 && target.swinging && rdist < 4.8
                        && now >= st.nextBlockCheck) {
                    st.nextBlockCheck = now + 10;
                    if (rnd.nextDouble() < dif.blockChance()) st.raiseAt = now + dif.blockReact();
                }
                if (st.raiseAt >= 0 && now >= st.raiseAt) {
                    st.raiseAt = -1;
                    bot.startUsingItem(InteractionHand.OFF_HAND);
                    st.blockUntil = now + 14 + rnd.nextInt(10);
                }
                if (bot.isUsingItem() && (now >= st.blockUntil || rdist > 6.5)) {
                    bot.stopUsingItem();
                    st.nextAttack = Math.max(st.nextAttack, now + 3);
                }
            }
            boolean blocking = bot.isUsingItem();

            // --- voo: elytramace (so mace) e spearmace (lunge com a lanca, troca pra mace no ar)
            boolean launched = false;
            if (flyer && !cfg.parado && !blocking && bot.onGround() && bot.hurtTime == 0
                    && dist > (spearFly ? 3.5 : 5.0) && dist < 16 && now >= st.nextLaunch) {
                double hs = spearFly ? 0.55 : 0.5;
                double vyl = spearFly ? 0.95 : 1.1;
                bot.setDeltaMovement(nx * hs, vyl, nz * hs);
                st.mv = new Vec3(nx * hs, 0, nz * hs);
                st.nextLaunch = now + dif.launchCd();
                st.nextAttack = Math.max(st.nextAttack, now + 12);
                st.flying = true;
                st.launchTick = now;
                launched = true;
                if (spearFly) {
                    if (holdingMace && st.spearStack != null) // garante a lanca na mao antes do lunge
                        bot.setItemSlot(EquipmentSlot.MAINHAND, st.spearStack.copy());
                    bot.swing(InteractionHand.MAIN_HAND);
                    level.sendParticles(ParticleTypes.CLOUD, bot.getX(), bot.getY() + 0.2, bot.getZ(),
                        8, 0.2, 0.1, 0.2, 0.05);
                    if (rnd.nextDouble() >= dif.swapMistake()) { // facil as vezes esquece de trocar
                        st.swapTo = st.maceStack.copy();
                        st.swapAt = now + dif.swapDelay();
                    }
                }
            }
            if (st.flying && bot.onGround() && now > st.launchTick + 4) {
                st.flying = false;
                if (spearFly && holdingMace && st.swapTo == null && st.spearStack != null) {
                    st.swapTo = st.spearStack.copy(); // volta pra lanca depois de pousar
                    st.swapAt = now + dif.swapDelay() + 3;
                }
            }

            // --- decisao de ataque (nao ataca com o escudo levantado)
            boolean inReach = rdist <= reach && Math.abs(rdy) < 3.0 && angErr < 45;
            boolean ready = !launched && !blocking && inReach && now >= st.nextAttack;
            boolean hit = false, jump = false, crit = false;
            Vec3 vel = bot.getDeltaMovement();
            if (ready) {
                if (st.planCrit && !cfg.parado) {
                    if (bot.onGround()) jump = true;
                    else if (vel.y < 0) { hit = true; crit = true; }
                } else hit = true;
            }

            // --- movimento humano: acelera/desacelera, strafe irregular, recuo apos golpe
            if (cfg.parado || bot.hurtTime > 0) {
                st.mv = Vec3.ZERO; // parado, ou deixa o knockback acontecer
            } else if (!launched) {
                double tx = 0, tz = 0;
                if (flyer && st.flying && !bot.onGround()) {
                    double sp = dist > 1.5 ? (spearFly ? 0.42 : 0.45) : 0.0;
                    tx = nx * sp;
                    tz = nz * sp;
                } else {
                    boolean paused = dif.pauses() && now < st.pauseUntil;
                    if (dif.pauses() && now >= st.pauseUntil && rnd.nextInt(90) == 0)
                        st.pauseUntil = now + 8 + rnd.nextInt(14);
                    if (now >= st.strafeUntil) {
                        st.strafeDir = rnd.nextBoolean() ? 1 : -1;
                        st.strafeUntil = now + dif.strafeMin()
                            + rnd.nextInt(dif.strafeMax() - dif.strafeMin() + 1);
                    }
                    double fwd;
                    if (now < st.backoffUntil) fwd = -0.9;
                    else if (dist > 3.2) fwd = 1.0;
                    else if (dist > 2.4) fwd = 0.35;
                    else if (dist < 1.5) fwd = -0.5;
                    else fwd = 0.0;
                    double side = dist < 5.5 ? dif.strafe() * st.strafeDir : 0.0;
                    double mx = nx * fwd - nz * side;
                    double mz = nz * fwd + nx * side;
                    double len = Math.hypot(mx, mz);
                    if (len > 1) { mx /= len; mz /= len; }
                    double sp = dist > 4.0 ? dif.sprint() : dif.speed();
                    if (blocking) sp *= 0.6; // andando com o escudo levantado
                    if (!paused) { tx = mx * sp; tz = mz * sp; }
                    if (bot.onGround() && !jump) {
                        if (bot.horizontalCollision && len > 0.1) jump = true;
                        else if (dif.sprintJump() && dist > 5.0 && rnd.nextInt(35) == 0) jump = true;
                    }
                }
                double acc = bot.onGround() ? 0.35 : 0.1;
                st.mv = st.mv.add((tx - st.mv.x) * acc, 0, (tz - st.mv.z) * acc);
                double vy = (jump && bot.onGround()) ? 0.42 : bot.getDeltaMovement().y;
                bot.setDeltaMovement(st.mv.x, vy, st.mv.z);
            }

            // --- golpe (o facil erra de vez em quando; o dificil nao erra)
            if (hit) {
                st.nextAttack = now + dif.cdMin() + rnd.nextInt(dif.cdMax() - dif.cdMin() + 1);
                st.planCrit = rnd.nextDouble() < dif.jumpChance();
                bot.swing(InteractionHand.MAIN_HAND);
                if (rnd.nextDouble() < dif.hitChance()) {
                    double dmg;
                    if (crit && holdingMace) { // smash do mace conforme a altura
                        dmg = smash(fall);
                        level.sendParticles(ParticleTypes.EXPLOSION, target.getX(), target.getY() + 0.2,
                            target.getZ(), 1, 0, 0, 0, 0);
                        PEAK.put(id, y);
                    } else {
                        dmg = weaponDamage(main);
                        if (crit) dmg *= 1.5;
                    }
                    target.hurtServer(level, level.damageSources().mobAttack(bot), (float) dmg);
                    if (rnd.nextDouble() < dif.backoff()) st.backoffUntil = now + 3 + rnd.nextInt(4);
                }
            }

            // --- crystal / anchor: explosao simulada (nao quebra blocos)
            if ((tipo.equals("crystal") || tipo.equals("anchor")) && now >= st.nextBlast) {
                boolean crystal = tipo.equals("crystal");
                if (rdist <= (crystal ? 6.0 : 5.0)) {
                    st.nextBlast = now + dif.blastCd() + (dif.hitChance() >= 1.0 ? 0 : rnd.nextInt(15))
                        + (crystal ? 0 : 20);
                    if (rnd.nextDouble() < dif.hitChance()) {
                        bot.swing(InteractionHand.OFF_HAND);
                        level.sendParticles(ParticleTypes.EXPLOSION, target.getX(), target.getY() + 0.5,
                            target.getZ(), 2, 0.3, 0.3, 0.3, 0);
                        target.hurtServer(level, level.damageSources().explosion(bot, bot),
                            crystal ? 10f : 12f);
                    }
                }
            }
        }
    }
}
