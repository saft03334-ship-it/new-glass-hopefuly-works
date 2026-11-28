package com.example.glasstrader;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Never moves the player (the water does that). While switched on it:
 *  - right-clicks the input chest and takes N stacks of emeralds when it's in reach and you're low,
 *  - right-clicks every villager in reach that sells glass for emeralds, in order along your direction
 *    of travel (the ones you are about to leave behind first), and trades as fast as possible,
 *  - right-clicks the output chest and dumps all glass when it's in reach.
 */
public class GlassTraderClient implements ClientModInitializer {

    private enum Phase { IDLE, OPEN_CHEST, WAIT_CHEST, CHEST_CLICKS, TRADE_NEXT, WAIT_TRADE, TRADING }

    private static final int SCREEN_TIMEOUT = 40;
    private static final int MAX_FAILS = 5;
    private static final int CHEST_COOLDOWN = 40;    // ticks before the same chest is opened again
    private static final int CHEST_RETRY = 100;      // ticks to back off after a chest gave no progress
    private static final double REACH_SLACK = 0.5;   // server allows ~1.0 extra, so be a bit generous
    private static final int SYNC_WAIT = 10;         // ticks to wait for a GUI's contents to arrive

    private final Deque<Runnable> clicks = new ArrayDeque<>();
    private final List<VillagerEntity> villagers = new ArrayList<>();
    private final Map<Integer, Integer> lastSeen = new HashMap<>();
    private final Set<Integer> notGlass = new HashSet<>();   // villagers that never sell the wanted item

    private Config cfg;
    private KeyBinding openKey;
    private BlockPos lookedAt;

    private boolean enabled;
    private Phase phase = Phase.IDLE;
    private int timer, wait, now, vIdx, tradeIdx, stuck, fails, inputReadyAt, outputReadyAt;
    private BlockPos chestPos;
    private boolean chestIsInput;
    private VillagerEntity curVillager;
    private int chestStart;   // emeralds (input) or glass (output) held when the chest was opened

    // smoothed horizontal direction the player is travelling in (used to order villagers)
    private double dirX, dirZ, prevX, prevZ;
    private boolean havePrev;

    // ------------------------------------------------------------------ setup / GUI access

    @Override
    public void onInitializeClient() {
        cfg = Config.load();
        KeyBinding.Category category = KeyBinding.Category.create(Identifier.of("glasstrader", "main"));
        openKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.glasstrader.gui", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, category));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    public Config getConfig() { return cfg; }
    public BlockPos getLookedAt() { return lookedAt; }
    public boolean isEnabled() { return enabled; }

    public void setEnabled(boolean on) {
        MinecraftClient mc = MinecraftClient.getInstance();
        clicks.clear();
        phase = Phase.IDLE;
        wait = 0;
        fails = 0;
        stuck = 0;
        curVillager = null;
        if (on) {
            inputReadyAt = 0;
            outputReadyAt = 0;
            lastSeen.clear();
            notGlass.clear();
            havePrev = false;
            dirX = 0;
            dirZ = 0;
        } else if (mc.player != null && mc.player.currentScreenHandler != mc.player.playerScreenHandler) {
            mc.player.closeHandledScreen();
        }
        enabled = on;
        if (mc.player != null) mc.player.sendMessage(Text.literal("[GlassTrader] " + (on ? "ON" : "OFF")), false);
    }

    /** Live line shown above the hotbar so you can see what is (not) happening. */
    private String status(MinecraftClient mc, ClientPlayerEntity p) {
        List<VillagerEntity> all = mc.world.getEntitiesByClass(VillagerEntity.class,
            p.getBoundingBox().expand(8.0), VillagerEntity::isAlive);
        int reach = 0, ready = 0;
        for (VillagerEntity v : all) {
            if (!inReach(p, v)) continue;
            reach++;
            if (!v.isBaby() && !notGlass.contains(v.getId())
                && now - lastSeen.getOrDefault(v.getId(), -1_000_000) >= cfg.revisitTicks) ready++;
        }
        return "[GT] " + phase
            + " | screen " + (mc.currentScreen == null ? "none" : mc.currentScreen.getClass().getSimpleName())
            + " | emeralds " + count(p, Items.EMERALD) + " | room " + hasRoom(p)
            + " | input " + reachText(p, cfg.input()) + " | output " + reachText(p, cfg.output())
            + " | villagers " + all.size() + " near, " + reach + " in reach, " + ready + " ready";
    }

    private String reachText(ClientPlayerEntity p, BlockPos pos) {
        return pos == null ? "NOT SET" : p.canInteractWithBlockAt(pos, 0.0) ? "in reach" : "too far";
    }

    private void disable(ClientPlayerEntity p, String reason) {
        setEnabled(false);
        if (p != null) p.sendMessage(Text.literal("[GlassTrader] Turned off: " + reason), false);
    }

    // ------------------------------------------------------------------ tick

    private void tick(MinecraftClient mc) {
        while (openKey.wasPressed()) {
            if (mc.currentScreen == null && mc.player != null) {
                lookedAt = (mc.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK)
                    ? hit.getBlockPos() : null;
                mc.setScreen(new TraderScreen(this));
            }
        }
        if (!enabled) return;

        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null || mc.interactionManager == null) {
            enabled = false;
            return;
        }
        now++;
        trackMotion(p);
        if (cfg.statusBar && now % 10 == 0) p.sendMessage(Text.literal(status(mc, p)), true);
        if (wait > 0) {
            wait--;
            return;
        }
        timer++;

        switch (phase) {
            case IDLE -> idle(mc, p);
            case OPEN_CHEST -> openChest(mc, p);
            case WAIT_CHEST -> waitChest(mc, p);
            case CHEST_CLICKS -> {
                runClicks();
                if (clicks.isEmpty()) finishChest(p);
            }
            case TRADE_NEXT -> tradeNext(mc, p);
            case WAIT_TRADE -> waitTrade(mc, p);
            case TRADING -> doTrading(mc, p);
        }
    }

    private void go(Phase next) {
        phase = next;
        timer = 0;
    }

    private void trackMotion(ClientPlayerEntity p) {
        double x = p.getX(), z = p.getZ();
        if (havePrev) {
            double dx = x - prevX, dz = z - prevZ;
            if (dx * dx + dz * dz > 1e-6) {
                dirX = dirX * 0.9 + dx * 0.1;
                dirZ = dirZ * 0.9 + dz * 0.1;
            }
        }
        prevX = x;
        prevZ = z;
        havePrev = true;
    }

    /** Decide what to do next: refill emeralds, empty glass, or trade with villagers in reach. */
    private void idle(MinecraftClient mc, ClientPlayerEntity p) {
        if (mc.currentScreen != null) return;

        BlockPos in = cfg.input();
        if (in != null && now >= inputReadyAt && count(p, Items.EMERALD) < cfg.refillBelow
            && p.getInventory().getEmptySlot() != -1 && p.canInteractWithBlockAt(in, 0.0)) {
            inputReadyAt = now + CHEST_COOLDOWN;
            startChest(in, true);
            return;
        }

        BlockPos out = cfg.output();
        if (out != null && now >= outputReadyAt && count(p, glass()) > 0 && p.canInteractWithBlockAt(out, 0.0)) {
            outputReadyAt = now + CHEST_COOLDOWN;
            startChest(out, false);
            return;
        }

        {
            List<VillagerEntity> near = mc.world.getEntitiesByClass(VillagerEntity.class,
                p.getBoundingBox().expand(8.0),
                v -> v.isAlive() && !v.isBaby() && !notGlass.contains(v.getId())
                    && inReach(p, v)
                    && now - lastSeen.getOrDefault(v.getId(), -1_000_000) >= cfg.revisitTicks);
            if (!near.isEmpty()) {
                sortInOrder(p, near);
                villagers.clear();
                villagers.addAll(near);
                vIdx = 0;
                go(Phase.TRADE_NEXT);
                tradeNext(mc, p);   // start immediately, no wasted tick
            }
        }
    }

    /**
     * Fixed, repeatable order along the axis you are travelling (X or Z): the villager furthest behind you
     * (about to leave reach) first, the furthest ahead last. Ties go by the other axis, then height, then id.
     */
    private void sortInOrder(ClientPlayerEntity p, List<VillagerEntity> list) {
        final boolean alongX = Math.abs(dirX) >= Math.abs(dirZ);
        final double along = alongX ? dirX : dirZ;
        final int sign = along < 0 ? -1 : 1;
        list.sort(Comparator
            .comparingInt((VillagerEntity v) -> sign * (int) Math.floor(alongX ? v.getX() : v.getZ()))
            .thenComparingInt(v -> (int) Math.floor(alongX ? v.getZ() : v.getX()))
            .thenComparingInt(v -> (int) Math.floor(v.getY()))
            .thenComparingInt(VillagerEntity::getId));
    }

    // ------------------------------------------------------------------ chests

    private void startChest(BlockPos pos, boolean input) {
        chestPos = pos;
        chestIsInput = input;
        go(Phase.OPEN_CHEST);
    }

    /** Right-clicks the chest on the face that points at the player. No aiming delay needed. */
    private void openChest(MinecraftClient mc, ClientPlayerEntity p) {
        if (mc.currentScreen != null) return;
        if (!p.canInteractWithBlockAt(chestPos, 0.0)) {   // drifted out of reach, try again later
            go(Phase.IDLE);
            return;
        }
        Vec3d c = Vec3d.ofCenter(chestPos);
        Vec3d d = p.getEyePos().subtract(c);
        double ax = Math.abs(d.x), ay = Math.abs(d.y), az = Math.abs(d.z);
        Direction side;
        if (ay >= ax && ay >= az) side = d.y > 0 ? Direction.UP : Direction.DOWN;
        else if (ax >= az)        side = d.x > 0 ? Direction.EAST : Direction.WEST;
        else                      side = d.z > 0 ? Direction.SOUTH : Direction.NORTH;
        Vec3d hitPos = c.add(side.getOffsetX() * 0.5, side.getOffsetY() * 0.5, side.getOffsetZ() * 0.5);

        lookAt(p, c);
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND,
            new BlockHitResult(hitPos, side, chestPos, false));
        go(Phase.WAIT_CHEST);
    }

    private void waitChest(MinecraftClient mc, ClientPlayerEntity p) {
        if (p.currentScreenHandler instanceof GenericContainerScreenHandler h) {
            if (clicks.isEmpty()) {
                chestStart = chestIsInput ? count(p, Items.EMERALD) : count(p, glass());
                if (chestIsInput) queueTakeEmeralds(mc, p, h);
                else queueDeposit(mc, p, h);
            }
            if (clicks.isEmpty()) {
                // The slot contents may not have arrived yet - look again for a few ticks before giving up.
                if (timer < SYNC_WAIT) return;
                p.closeHandledScreen();
                wait = 1;
                if (chestIsInput) inputReadyAt = now + CHEST_RETRY;
                else outputReadyAt = now + CHEST_RETRY;
                go(Phase.IDLE);
                return;
            }
            fails = 0;
            go(Phase.CHEST_CLICKS);
        } else if (timer > SCREEN_TIMEOUT) {
            p.closeHandledScreen();
            if (++fails >= MAX_FAILS) {
                disable(p, "the chest would not open (too many failures)");
                return;
            }
            wait = 10;
            go(Phase.IDLE);
        }
    }

    private int emeraldTarget() {
        return Math.max(1, cfg.emeraldStacks) * 64;
    }

    /** Queues whole emerald stacks until the inventory would hold emeraldStacks * 64. */
    private void queueTakeEmeralds(MinecraftClient mc, ClientPlayerEntity p, GenericContainerScreenHandler h) {
        int need = emeraldTarget() - count(p, Items.EMERALD);
        int chestSize = h.getRows() * 9;
        for (int i = 0; i < chestSize && need > 0; i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (s.isOf(Items.EMERALD)) {
                final int slot = i;
                clicks.add(() -> click(mc, p, h, slot, 0, SlotActionType.QUICK_MOVE));
                need -= s.getCount();
            }
        }
    }

    /**
     * Called when all clicks of one chest visit are done. Closes the chest and, if there is still work to do
     * (not enough emeralds yet / glass left) and the last visit made progress, right-clicks it again.
     */
    private void finishChest(ClientPlayerEntity p) {
        p.closeHandledScreen();
        wait = 1;
        int have = chestIsInput ? count(p, Items.EMERALD) : count(p, glass());
        boolean progress = chestIsInput ? have > chestStart : have < chestStart;
        boolean more = chestIsInput
            ? have < emeraldTarget() && p.getInventory().getEmptySlot() != -1
            : have > 0;
        if (progress && more) {
            go(Phase.OPEN_CHEST);   // keep right-clicking until done
            return;
        }
        if (!progress) {            // chest empty / full: stop hammering it
            if (chestIsInput) inputReadyAt = now + CHEST_RETRY;
            else outputReadyAt = now + CHEST_RETRY;
        }
        go(Phase.IDLE);
    }

    /** Moves all glass from the inventory into the chest. */
    private void queueDeposit(MinecraftClient mc, ClientPlayerEntity p, GenericContainerScreenHandler h) {
        int chestSize = h.getRows() * 9;
        Item g = glass();
        for (int i = chestSize; i < h.slots.size(); i++) {
            if (h.getSlot(i).getStack().isOf(g)) {
                final int slot = i;
                clicks.add(() -> click(mc, p, h, slot, 0, SlotActionType.QUICK_MOVE));
            }
        }
    }

    private void click(MinecraftClient mc, ClientPlayerEntity p, ScreenHandler h, int slot, int button, SlotActionType type) {
        mc.interactionManager.clickSlot(h.syncId, slot, button, type, p);
    }

    private void runClicks() {
        for (int i = 0; i < Math.max(1, cfg.clicksPerTick) && !clicks.isEmpty(); i++) {
            clicks.poll().run();
        }
    }

    // ------------------------------------------------------------------ villagers / trading

    /** Right-clicks the next villager in the list. Called straight after the previous GUI closes. */
    private void tradeNext(MinecraftClient mc, ClientPlayerEntity p) {
        if (mc.currentScreen != null) return;
        while (vIdx < villagers.size()) {
            VillagerEntity v = villagers.get(vIdx++);
            if (!v.isAlive() || !inReach(p, v)) continue;   // left reach, picked up next pass

            lookAt(p, v.getEntityPos().add(0, v.getHeight() * 0.6, 0));
            lastSeen.put(v.getId(), now);
            curVillager = v;
            mc.interactionManager.interactEntity(p, v, Hand.MAIN_HAND);
            go(Phase.WAIT_TRADE);
            return;
        }
        go(Phase.IDLE);
    }

    private void waitTrade(MinecraftClient mc, ClientPlayerEntity p) {
        if (p.currentScreenHandler instanceof MerchantScreenHandler m) {
            TradeOfferList offers = m.getRecipes();
            if (offers.isEmpty() && timer < 6) return;   // offer list packet not here yet

            int idx = findGlassOffer(offers, false);
            if (idx < 0) {
                // either not a glass seller at all (remember that) or just sold out for now
                if (curVillager != null && findGlassOffer(offers, true) < 0) notGlass.add(curVillager.getId());
                finishVillager(mc, p);
                return;
            }
            tradeIdx = idx;
            stuck = 0;
            go(Phase.TRADING);
            doTrading(mc, p);    // trade in the very same tick the GUI opened
        } else if (timer > SCREEN_TIMEOUT) {
            // GUI never opened: forget this villager so it gets retried on the next pass
            if (curVillager != null) lastSeen.remove(curVillager.getId());
            finishVillager(mc, p);
        }
    }

    /**
     * Select the trade and shift-click the result, over and over inside one tick.
     * One shift-click on the result already repeats the trade until the input slot runs dry.
     */
    private void doTrading(MinecraftClient mc, ClientPlayerEntity p) {
        if (!(p.currentScreenHandler instanceof MerchantScreenHandler m)) {
            go(Phase.TRADE_NEXT);
            tradeNext(mc, p);
            return;
        }
        int rounds = Math.max(1, cfg.tradesPerTick);
        for (int n = 0; n < rounds; n++) {
            if (!hasRoom(p)) {
                finishVillager(mc, p);
                return;
            }
            if (!m.getSlot(2).hasStack()) {
                TradeOfferList offers = m.getRecipes();
                if (tradeIdx >= offers.size() || offers.get(tradeIdx).isDisabled()) {
                    finishVillager(mc, p);
                    return;
                }
                m.setRecipeIndex(tradeIdx);
                m.switchTo(tradeIdx);
                mc.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(tradeIdx));
                if (!m.getSlot(2).hasStack()) {
                    if (n == 0 && ++stuck <= 3) return;   // give the client a tick to fill the slot
                    finishVillager(mc, p);                // out of emeralds / sold out
                    return;
                }
            }
            stuck = 0;
            mc.interactionManager.clickSlot(m.syncId, 2, 0, SlotActionType.QUICK_MOVE, p);
        }
        // hit the per-tick cap: carry on next tick (phase stays TRADING)
    }

    /** Close the villager GUI and go straight on to the next villager in the same tick. */
    private void finishVillager(MinecraftClient mc, ClientPlayerEntity p) {
        p.closeHandledScreen();
        go(Phase.TRADE_NEXT);
        tradeNext(mc, p);
    }

    /** First usable offer: emeralds only -> configured item. */
    private int findGlassOffer(TradeOfferList offers, boolean includeDisabled) {
        Item want = glass();
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            if (!includeDisabled && o.isDisabled()) continue;
            if (!o.getSellItem().isOf(want)) continue;
            if (!o.getDisplayedFirstBuyItem().isOf(Items.EMERALD)) continue;
            if (!o.getDisplayedSecondBuyItem().isEmpty()) continue;
            return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------ helpers

    /** True if the villager is close enough to right-click (distance from eyes to its hitbox). */
    private boolean inReach(ClientPlayerEntity p, VillagerEntity v) {
        Box b = v.getBoundingBox();
        Vec3d e = p.getEyePos();
        double dx = Math.max(Math.max(b.minX - e.x, 0), e.x - b.maxX);
        double dy = Math.max(Math.max(b.minY - e.y, 0), e.y - b.maxY);
        double dz = Math.max(Math.max(b.minZ - e.z, 0), e.z - b.maxZ);
        double r = cfg.villagerReach;
        return dx * dx + dy * dy + dz * dz <= r * r;
    }

    /** Turns the camera toward a point. */
    private void lookAt(ClientPlayerEntity p, Vec3d target) {
        Vec3d e = p.getEyePos();
        double dx = target.x - e.x, dy = target.y - e.y, dz = target.z - e.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        p.setPitch((float) -Math.toDegrees(Math.atan2(dy, h)));
    }

    private Item glass() {
        Identifier id = Identifier.tryParse(cfg.tradeItem);
        return id == null ? Items.GLASS : Registries.ITEM.get(id);
    }

    private int count(ClientPlayerEntity p, Item item) {
        int total = 0;
        int size = Math.min(36, p.getInventory().size());
        for (int i = 0; i < size; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isOf(item)) total += s.getCount();
        }
        return total;
    }

    private boolean hasRoom(ClientPlayerEntity p) {
        if (p.getInventory().getEmptySlot() != -1) return true;
        Item g = glass();
        int size = Math.min(36, p.getInventory().size());
        for (int i = 0; i < size; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isOf(g) && s.getCount() < s.getMaxCount()) return true;
        }
        return false;
    }
}
