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
import java.util.List;
import java.util.Map;

/**
 * Never moves the player (the water does that). While switched on it:
 *  - right-clicks the input chest and takes N stacks of emeralds when it's in reach and you're low,
 *  - trades with every villager in reach that sells glass for emeralds,
 *  - right-clicks the output chest and dumps all glass when it's in reach.
 */
public class GlassTraderClient implements ClientModInitializer {

    private enum Phase { IDLE, OPEN_CHEST, WAIT_CHEST, CHEST_CLICKS, TRADE_NEXT, WAIT_TRADE, TRADING }

    private static final int SCREEN_TIMEOUT = 40;
    private static final int MAX_FAILS = 5;
    private static final int CHEST_COOLDOWN = 100;   // ticks before the same chest is opened again

    private final Deque<Runnable> clicks = new ArrayDeque<>();
    private final List<VillagerEntity> villagers = new ArrayList<>();
    private final Map<Integer, Integer> lastSeen = new HashMap<>();

    private Config cfg;
    private KeyBinding openKey;
    private BlockPos lookedAt;

    private boolean enabled;
    private Phase phase = Phase.IDLE;
    private int timer, wait, now, vIdx, tradeIdx, stuck, fails, inputReadyAt, outputReadyAt;
    private boolean aimed;
    private BlockPos chestPos;
    private boolean chestIsInput;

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
        aimed = false;
        wait = 0;
        fails = 0;
        if (on) {
            inputReadyAt = 0;
            outputReadyAt = 0;
            lastSeen.clear();
        } else if (mc.player != null && mc.player.currentScreenHandler != mc.player.playerScreenHandler) {
            mc.player.closeHandledScreen();
        }
        enabled = on;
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
        if (wait > 0) {
            wait--;
            return;
        }
        timer++;

        switch (phase) {
            case IDLE -> idle(mc, p);
            case OPEN_CHEST -> {
                if (mc.currentScreen != null) return;
                if (!p.canInteractWithBlockAt(chestPos, 0.0)) {   // drifted out of reach, try again later
                    go(Phase.IDLE);
                    return;
                }
                if (!aim(p, Vec3d.ofCenter(chestPos))) return;
                BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(chestPos), Direction.UP, chestPos, false);
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
                go(Phase.WAIT_CHEST);
            }
            case WAIT_CHEST -> {
                if (p.currentScreenHandler instanceof GenericContainerScreenHandler h) {
                    fails = 0;
                    if (chestIsInput) queueTakeEmeralds(mc, p, h);
                    else queueDeposit(mc, p, h);
                    go(Phase.CHEST_CLICKS);
                } else if (timer > SCREEN_TIMEOUT) {
                    p.closeHandledScreen();
                    if (++fails >= MAX_FAILS) {
                        disable(p, "the chest would not open (too many failures)");
                        return;
                    }
                    wait = 20;
                    go(Phase.IDLE);
                }
            }
            case CHEST_CLICKS -> {
                runClicks();
                if (clicks.isEmpty()) {
                    p.closeHandledScreen();
                    wait = 3;
                    go(Phase.IDLE);
                }
            }
            case TRADE_NEXT -> {
                if (mc.currentScreen != null) return;
                if (vIdx >= villagers.size() || count(p, Items.EMERALD) == 0) {
                    go(Phase.IDLE);
                    return;
                }
                VillagerEntity v = villagers.get(vIdx);
                if (!v.isAlive() || !p.canInteractWithEntity(v, 0.0)) {
                    vIdx++;
                    return;
                }
                if (!aim(p, v.getEntityPos().add(0, v.getHeight() * 0.6, 0))) return;
                vIdx++;
                lastSeen.put(v.getId(), now);
                mc.interactionManager.interactEntity(p, v, Hand.MAIN_HAND);
                go(Phase.WAIT_TRADE);
            }
            case WAIT_TRADE -> {
                if (p.currentScreenHandler instanceof MerchantScreenHandler m) {
                    int idx = findGlassOffer(m.getRecipes());
                    if (idx < 0) {
                        p.closeHandledScreen();   // not a glass villager, or sold out
                        wait = 2;
                        go(Phase.TRADE_NEXT);
                    } else {
                        tradeIdx = idx;
                        stuck = 0;
                        go(Phase.TRADING);
                    }
                } else if (timer > SCREEN_TIMEOUT) {
                    p.closeHandledScreen();
                    wait = 2;
                    go(Phase.TRADE_NEXT);
                }
            }
            case TRADING -> doTrading(mc, p);
        }
    }

    private void go(Phase next) {
        phase = next;
        timer = 0;
    }

    /** Decide what to do next: refill emeralds, empty glass, or trade with villagers in reach. */
    private void idle(MinecraftClient mc, ClientPlayerEntity p) {
        if (mc.currentScreen != null) return;

        BlockPos in = cfg.input();
        if (in != null && now >= inputReadyAt && count(p, Items.EMERALD) < 64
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

        if (count(p, Items.EMERALD) > 0 && hasRoom(p)) {
            List<VillagerEntity> near = mc.world.getEntitiesByClass(VillagerEntity.class,
                p.getBoundingBox().expand(8.0),
                v -> v.isAlive() && !v.isBaby() && p.canInteractWithEntity(v, 0.0)
                    && now - lastSeen.getOrDefault(v.getId(), -1_000_000) >= cfg.revisitTicks);
            if (!near.isEmpty()) {
                villagers.clear();
                villagers.addAll(near);
                villagers.sort(Comparator.comparingInt(VillagerEntity::getId));
                vIdx = 0;
                aimed = false;
                go(Phase.TRADE_NEXT);
            }
        }
    }

    private void startChest(BlockPos pos, boolean input) {
        chestPos = pos;
        chestIsInput = input;
        aimed = false;
        go(Phase.OPEN_CHEST);
    }

    /** Turns the camera toward a point. Returns true once it has been aimed for 2 ticks. */
    private boolean aim(ClientPlayerEntity p, Vec3d target) {
        Vec3d e = p.getEyePos();
        double dx = target.x - e.x, dy = target.y - e.y, dz = target.z - e.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        p.setPitch((float) -Math.toDegrees(Math.atan2(dy, h)));
        if (!aimed) {
            aimed = true;
            wait = 2;      // let the rotation reach the server before clicking
            return false;
        }
        aimed = false;
        return true;
    }

    // ------------------------------------------------------------------ trading

    private void doTrading(MinecraftClient mc, ClientPlayerEntity p) {
        if (!(p.currentScreenHandler instanceof MerchantScreenHandler m)) {
            wait = 2;
            go(Phase.TRADE_NEXT);
            return;
        }
        TradeOfferList offers = m.getRecipes();
        if (tradeIdx >= offers.size() || !hasRoom(p)) {
            p.closeHandledScreen();
            wait = 2;
            go(hasRoom(p) ? Phase.TRADE_NEXT : Phase.IDLE);
            return;
        }
        TradeOffer o = offers.get(tradeIdx);
        if (o.isDisabled() || count(p, Items.EMERALD) < o.getDisplayedFirstBuyItem().getCount()) {
            p.closeHandledScreen();
            wait = 2;
            go(Phase.TRADE_NEXT);
            return;
        }

        if (m.getSlot(2).hasStack()) {
            mc.interactionManager.clickSlot(m.syncId, 2, 0, SlotActionType.QUICK_MOVE, p);
            stuck = 0;
            wait = Math.max(1, cfg.tradeDelayTicks);
        } else {
            m.setRecipeIndex(tradeIdx);
            m.switchTo(tradeIdx);
            mc.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(tradeIdx));
            wait = 1;
            if (++stuck > 15) {
                p.closeHandledScreen();
                wait = 2;
                go(Phase.TRADE_NEXT);
            }
        }
    }

    /** First usable offer: emeralds only -> configured item, not sold out. */
    private int findGlassOffer(TradeOfferList offers) {
        Item want = glass();
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            if (o.isDisabled()) continue;
            if (!o.getSellItem().isOf(want)) continue;
            if (!o.getDisplayedFirstBuyItem().isOf(Items.EMERALD)) continue;
            if (!o.getDisplayedSecondBuyItem().isEmpty()) continue;
            return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------ chests

    /** Takes up to cfg.emeraldStacks whole stacks of emeralds. */
    private void queueTakeEmeralds(MinecraftClient mc, ClientPlayerEntity p, GenericContainerScreenHandler h) {
        int stacksLeft = cfg.emeraldStacks;
        int chestSize = h.getRows() * 9;
        for (int i = 0; i < chestSize && stacksLeft > 0; i++) {
            if (h.getSlot(i).getStack().isOf(Items.EMERALD)) {
                final int slot = i;
                clicks.add(() -> click(mc, p, h, slot, 0, SlotActionType.QUICK_MOVE));
                stacksLeft--;
            }
        }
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

    // ------------------------------------------------------------------ helpers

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
