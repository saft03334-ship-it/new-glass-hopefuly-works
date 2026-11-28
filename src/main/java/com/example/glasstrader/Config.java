package com.example.glasstrader;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.math.BlockPos;

import java.nio.file.Files;
import java.nio.file.Path;

public class Config {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("glasstrader.json");

    /** Full stacks of emeralds taken from the input chest each time. */
    public int emeraldStacks = 7;
    /** Only trades that give this item are used. */
    public String tradeItem = "minecraft:glass";
    /** Ticks before the same villager is traded with again (1200 = 60 s). */
    public int revisitTicks = 1200;
    /** Inventory clicks sent per tick while moving items in/out of chests. */
    public int clicksPerTick = 6;
    /** Max "select trade + shift-click result" rounds per tick inside a villager GUI. */
    public int tradesPerTick = 8;
    /** Refill from the input chest when you hold fewer emeralds than this. It then keeps going until emeraldStacks * 64. */
    public int refillBelow = 64;

    /** How far (blocks, eyes to villager hitbox) a villager can be and still get right-clicked. */
    public double villagerReach = 3.9;
    /** Show a live status line above the hotbar while the trader is on. */
    public boolean statusBar = true;

    public int[] inputChest;   // {x, y, z} or null
    public int[] outputChest;  // {x, y, z} or null

    public BlockPos input()  { return inputChest  == null ? null : new BlockPos(inputChest[0],  inputChest[1],  inputChest[2]); }
    public BlockPos output() { return outputChest == null ? null : new BlockPos(outputChest[0], outputChest[1], outputChest[2]); }

    public static Config load() {
        try {
            if (Files.exists(FILE)) {
                Config c = GSON.fromJson(Files.readString(FILE), Config.class);
                if (c != null) return c;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        Config c = new Config();
        c.save();
        return c;
    }

    public void save() {
        try {
            Files.writeString(FILE, GSON.toJson(this));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
