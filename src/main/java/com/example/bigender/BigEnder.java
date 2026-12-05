package com.example.bigender;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EquipmentSlot;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class BigEnder implements ModInitializer {

    static final int SIZE = 54; // double chest

    // ---- config: config/bigender.json -----------------------------------
    static class Settings {
        /** /ec <player> (ops only): true = ops can take/put items, false = view only. */
        boolean opCanTakeItemsFromOthers = true;
        /** /invsee <player> (ops only): true = ops can take/put items, false = view only. */
        boolean opCanEditInventories = true;
    }
    static Settings settings = new Settings();

    static void loadSettings() {
        Path f = FabricLoader.getInstance().getConfigDir().resolve("bigender.json");
        Settings st = new Settings();
        try {
            if (Files.exists(f)) {
                try (Reader r = Files.newBufferedReader(f)) {
                    Settings x = new Gson().fromJson(r, Settings.class);
                    if (x != null) st = x;
                }
            }
            try (Writer w = Files.newBufferedWriter(f)) {
                new GsonBuilder().setPrettyPrinting().create().toJson(st, w);
            }
        } catch (Exception e) { e.printStackTrace(); }
        settings = st;
    }

    // ---- storage ---------------------------------------------------------
    /** Saved on the player, survives restarts and death. */
    static final AttachmentType<List<ItemStack>> DATA = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath("bigender", "chest"),
            b -> b.persistent(ItemStack.OPTIONAL_CODEC.listOf()).copyOnDeath());

    /** One live container per player, shared by the owner and any op looking at it, so they always see the same items. */
    static final Map<UUID, BigContainer> live = new ConcurrentHashMap<>();
    static final Map<String, Integer> lidViewers = new ConcurrentHashMap<>();

    static class BigContainer extends SimpleContainer {
        ServerPlayer owner;
        boolean ready = false;
        int viewers = 0;

        BigContainer(ServerPlayer owner) {
            super(SIZE);
            this.owner = owner;
            List<ItemStack> saved = owner.getAttached(DATA);
            if (saved != null) {
                for (int i = 0; i < SIZE && i < saved.size(); i++) setItem(i, saved.get(i).copy());
                ready = true;
            } else {
                // first open: move everything from the vanilla 27-slot ender chest into slots 0-26
                Container vanilla = owner.getEnderChestInventory();
                for (int i = 0; i < vanilla.getContainerSize() && i < SIZE; i++) setItem(i, vanilla.getItem(i).copy());
                ready = true;
                save();
                vanilla.clearContent(); // avoids duplicates; items now live in the big chest
            }
        }

        @Override
        public void setChanged() {
            super.setChanged();
            if (ready) save();
        }

        void save() {
            List<ItemStack> l = new ArrayList<>(SIZE);
            for (int i = 0; i < SIZE; i++) l.add(getItem(i).copy());
            owner.setAttached(DATA, l);
        }
    }

    static BigContainer acquire(ServerPlayer owner) {
        BigContainer c = live.computeIfAbsent(owner.getUUID(), k -> new BigContainer(owner));
        if (c.owner != owner) { c.owner = owner; c.save(); } // owner re-joined while someone was still viewing
        c.viewers++;
        return c;
    }

    static void release(BigContainer c) {
        if (--c.viewers <= 0) live.remove(c.owner.getUUID(), c);
    }

    // ---- the menu --------------------------------------------------------
    static class BigMenu extends ChestMenu {
        final BigContainer big;
        final boolean readOnly;
        final ServerLevel lidLevel;
        final BlockPos lidPos;
        boolean closed = false;

        BigMenu(int id, Inventory inv, BigContainer big, boolean readOnly, ServerLevel lidLevel, BlockPos lidPos) {
            super(MenuType.GENERIC_9x6, id, inv, big, 6);
            this.big = big; this.readOnly = readOnly; this.lidLevel = lidLevel; this.lidPos = lidPos;
        }

        @Override
        public void clicked(int slotId, int button, ContainerInput type, Player player) {
            if (readOnly) { sendAllDataToRemote(); return; }
            super.clicked(slotId, button, type, player);
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            return readOnly ? ItemStack.EMPTY : super.quickMoveStack(player, index);
        }

        @Override
        public void removed(Player player) {
            super.removed(player);
            if (closed) return;
            closed = true;
            release(big);
            if (lidPos != null) lidClose(lidLevel, lidPos);
            else if (player instanceof ServerPlayer sp) soundTo(sp, "minecraft:block.ender_chest.close");
        }
    }

    static void open(ServerPlayer viewer, ServerPlayer owner, boolean readOnly, ServerLevel lidLevel, BlockPos lidPos) {
        BigContainer c = acquire(owner);
        String title = viewer == owner ? "Ender Chest" : owner.getGameProfile().name() + "'s Ender Chest";
        boolean opened = viewer.openMenu(new SimpleMenuProvider(
                (id, inv, pl) -> new BigMenu(id, inv, c, readOnly, lidLevel, lidPos),
                Component.literal(title))).isPresent();
        if (!opened) { release(c); return; }
        if (lidPos != null) lidOpen(lidLevel, lidPos);
        else soundTo(viewer, "minecraft:block.ender_chest.open");
    }

    // ---- lid animation + sound for the real ender chest block ------------
    static String key(ServerLevel lvl, BlockPos pos) { return lvl.dimension() + "@" + pos.asLong(); }

    static void lidOpen(ServerLevel lvl, BlockPos pos) {
        int n = lidViewers.merge(key(lvl, pos), 1, Integer::sum);
        lvl.blockEvent(pos, lvl.getBlockState(pos).getBlock(), 1, n);
        if (n == 1) sound(lvl, pos, "minecraft:block.ender_chest.open");
    }

    static void lidClose(ServerLevel lvl, BlockPos pos) {
        int n = lidViewers.merge(key(lvl, pos), -1, Integer::sum);
        if (n <= 0) { lidViewers.remove(key(lvl, pos)); n = 0; }
        lvl.blockEvent(pos, lvl.getBlockState(pos).getBlock(), 1, n);
        if (n == 0) sound(lvl, pos, "minecraft:block.ender_chest.close");
    }

    /** Plays a sound to just this player (used for /ec and /invsee, which have no chest block). */
    static void soundTo(ServerPlayer p, String id) {
        SoundEvent se = BuiltInRegistries.SOUND_EVENT.getValue(Identifier.parse(id));
        if (se != null) p.playNotifySound(se, SoundSource.BLOCKS, 0.5f, p.getRandom().nextFloat() * 0.1f + 0.9f);
    }

    static void sound(ServerLevel lvl, BlockPos pos, String id) {
        SoundEvent se = BuiltInRegistries.SOUND_EVENT.getValue(Identifier.parse(id));
        if (se != null) lvl.playSound((Player) null, pos, se, SoundSource.BLOCKS, 0.5f, lvl.getRandom().nextFloat() * 0.1f + 0.9f);
    }

    // ---- /invsee: live view of another player's inventory ----------------
    // Layout (6 rows):  row 0 = ARMOR compartment (helmet, chestplate, leggings, boots, _, offhand)
    //                   row 1 = divider
    //                   rows 2-4 = main inventory,  row 5 = hotbar
    static class InvContainer implements Container {
        final ServerPlayer target;
        final ItemStack fillTop = filler(" ");
        final ItemStack fillMid = filler("Inventory");

        InvContainer(ServerPlayer target) { this.target = target; }

        static ItemStack filler(String name) {
            ItemStack st = new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse("minecraft:gray_stained_glass_pane")));
            if (st.isEmpty()) st = new ItemStack(Items.PAPER);
            st.set(DataComponents.CUSTOM_NAME, Component.literal(name));
            return st;
        }

        static EquipmentSlot equip(int slot) {
            return switch (slot) {
                case 0 -> EquipmentSlot.HEAD;
                case 1 -> EquipmentSlot.CHEST;
                case 2 -> EquipmentSlot.LEGS;
                case 3 -> EquipmentSlot.FEET;
                case 5 -> EquipmentSlot.OFFHAND;
                default -> null;
            };
        }

        static int invIndex(int slot) {
            if (slot >= 18 && slot <= 44) return slot - 18 + 9; // main inventory
            if (slot >= 45 && slot <= 53) return slot - 45;     // hotbar
            return -1;
        }

        static boolean locked(int slot) { return equip(slot) == null && invIndex(slot) == -1; }

        @Override public int getContainerSize() { return 54; }
        @Override public boolean isEmpty() { return false; }

        @Override public ItemStack getItem(int slot) {
            if (slot < 0 || slot >= 54) return ItemStack.EMPTY;
            EquipmentSlot eq = equip(slot);
            if (eq != null) return target.getItemBySlot(eq);
            int idx = invIndex(slot);
            if (idx >= 0) return target.getInventory().getItem(idx);
            return slot < 9 ? fillTop : fillMid;
        }

        @Override public void setItem(int slot, ItemStack stack) {
            if (slot < 0 || slot >= 54) return;
            EquipmentSlot eq = equip(slot);
            if (eq != null) { target.setItemSlot(eq, stack); return; }
            int idx = invIndex(slot);
            if (idx >= 0) target.getInventory().setItem(idx, stack);
        }

        @Override public ItemStack removeItem(int slot, int amount) {
            if (locked(slot)) return ItemStack.EMPTY;
            ItemStack s = getItem(slot);
            if (s.isEmpty()) return ItemStack.EMPTY;
            ItemStack out = s.split(amount);
            setItem(slot, s.isEmpty() ? ItemStack.EMPTY : s);
            return out;
        }

        @Override public ItemStack removeItemNoUpdate(int slot) {
            if (locked(slot)) return ItemStack.EMPTY;
            ItemStack s = getItem(slot);
            setItem(slot, ItemStack.EMPTY);
            return s;
        }

        @Override public boolean canPlaceItem(int slot, ItemStack stack) { return !locked(slot); }
        @Override public void setChanged() { target.getInventory().setChanged(); }
        @Override public boolean stillValid(Player viewer) { return !target.isRemoved(); }
        @Override public void clearContent() { /* never wipe the target's inventory */ }
    }

    static class InvMenu extends ChestMenu {
        final boolean readOnly;

        InvMenu(int id, Inventory inv, InvContainer c, boolean readOnly) {
            super(MenuType.GENERIC_9x6, id, inv, c, 6);
            this.readOnly = readOnly;
        }

        @Override
        public void clicked(int slotId, int button, ContainerInput type, Player player) {
            if (readOnly || (slotId >= 0 && slotId < 54 && InvContainer.locked(slotId))) {
                sendAllDataToRemote();
                return;
            }
            super.clicked(slotId, button, type, player);
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            if (readOnly || (index >= 0 && index < 54 && InvContainer.locked(index))) return ItemStack.EMPTY;
            return super.quickMoveStack(player, index);
        }

        @Override
        public void removed(Player player) {
            super.removed(player);
            if (player instanceof ServerPlayer sp) soundTo(sp, "minecraft:block.chest.close");
        }
    }

    static int invsee(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer viewer = c.getSource().getPlayerOrException();
        ServerPlayer target = EntityArgument.getPlayer(c, "target");
        InvContainer ic = new InvContainer(target);
        boolean ro = !settings.opCanEditInventories;
        viewer.openMenu(new SimpleMenuProvider(
                (id, inv, pl) -> new InvMenu(id, inv, ic, ro),
                Component.literal(target.getGameProfile().name() + "'s Inventory")));
        soundTo(viewer, "minecraft:block.chest.open");
        return 1;
    }

    // ---- commands --------------------------------------------------------
    static int self(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = c.getSource().getPlayerOrException();
        open(p, p, false, null, null);
        return 1;
    }

    static int other(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer viewer = c.getSource().getPlayerOrException();
        ServerPlayer target = EntityArgument.getPlayer(c, "target");
        if (viewer == target) { open(viewer, viewer, false, null, null); return 1; }
        open(viewer, target, !settings.opCanTakeItemsFromOthers, null, null);
        return 1;
    }

    @Override
    public void onInitialize() {
        loadSettings();

        CommandRegistrationCallback.EVENT.register((d, reg, env) -> {
            for (String name : new String[]{"ec", "enderchest"}) {
                d.register(Commands.literal(name)
                    .executes(BigEnder::self)
                    .then(Commands.argument("target", EntityArgument.player())
                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)) // ops only
                        .executes(BigEnder::other)));
            }
        });

        // replaces the InvSee mod: /invsee <player> (ops only, online players). Ender chests use /ec [player].
        CommandRegistrationCallback.EVENT.register((d, reg, env) -> {
            d.register(Commands.literal("invsee")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.argument("target", EntityArgument.player()).executes(BigEnder::invsee)));
        });

        // right-clicking an ender chest block opens the big one (sneak to place blocks as normal)
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (player instanceof ServerPlayer sp && level instanceof ServerLevel sl
                    && !sp.isSpectator() && !sp.isShiftKeyDown()
                    && BuiltInRegistries.BLOCK.getKey(sl.getBlockState(hit.getBlockPos()).getBlock())
                        .toString().equals("minecraft:ender_chest")) {
                open(sp, sp, false, sl, hit.getBlockPos());
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });
    }
}
