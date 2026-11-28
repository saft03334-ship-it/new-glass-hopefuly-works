package com.example.glasstrader;

import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

/** The on/off menu. Opened with the "Open Glass Trader menu" key (Right Shift by default). */
public class TraderScreen extends Screen {
    private final GlassTraderClient mod;
    private ButtonWidget toggle, looking, setInput, setOutput, stacks;

    public TraderScreen(GlassTraderClient mod) {
        super(Text.literal("Glass Trader"));
        this.mod = mod;
    }

    @Override
    protected void init() {
        int w = 260, h = 20, cx = this.width / 2, x = cx - w / 2, y = this.height / 2 - 70;

        toggle = addDrawableChild(ButtonWidget.builder(Text.literal(""), b -> {
            mod.setEnabled(!mod.isEnabled());
            refresh();
        }).dimensions(x, y, w, h).build());

        looking = addDrawableChild(ButtonWidget.builder(Text.literal(""), b -> { })
            .dimensions(x, y + 30, w, h).build());
        looking.active = false;

        setInput = addDrawableChild(ButtonWidget.builder(Text.literal(""), b -> {
            BlockPos pos = mod.getLookedAt();
            if (pos != null) {
                mod.getConfig().inputChest = new int[]{pos.getX(), pos.getY(), pos.getZ()};
                mod.getConfig().save();
            }
            refresh();
        }).dimensions(x, y + 54, w, h).build());

        setOutput = addDrawableChild(ButtonWidget.builder(Text.literal(""), b -> {
            BlockPos pos = mod.getLookedAt();
            if (pos != null) {
                mod.getConfig().outputChest = new int[]{pos.getX(), pos.getY(), pos.getZ()};
                mod.getConfig().save();
            }
            refresh();
        }).dimensions(x, y + 78, w, h).build());

        addDrawableChild(ButtonWidget.builder(Text.literal("-"), b -> {
            Config c = mod.getConfig();
            c.emeraldStacks = Math.max(1, c.emeraldStacks - 1);
            c.save();
            refresh();
        }).dimensions(x, y + 108, 30, h).build());

        stacks = addDrawableChild(ButtonWidget.builder(Text.literal(""), b -> { })
            .dimensions(x + 34, y + 108, w - 68, h).build());
        stacks.active = false;

        addDrawableChild(ButtonWidget.builder(Text.literal("+"), b -> {
            Config c = mod.getConfig();
            c.emeraldStacks = Math.min(36, c.emeraldStacks + 1);
            c.save();
            refresh();
        }).dimensions(x + w - 30, y + 108, 30, h).build());

        addDrawableChild(ButtonWidget.builder(Text.literal("Done"), b -> this.close())
            .dimensions(x, y + 140, w, h).build());

        refresh();
    }

    private static String fmt(int[] p) {
        return p == null ? "NOT SET" : p[0] + " " + p[1] + " " + p[2];
    }

    private void refresh() {
        Config c = mod.getConfig();
        BlockPos look = mod.getLookedAt();
        toggle.setMessage(Text.literal(mod.isEnabled() ? "Trader: ON  (click to turn off)" : "Trader: OFF  (click to turn on)"));
        looking.setMessage(Text.literal("Block you were looking at: "
            + (look == null ? "none" : look.getX() + " " + look.getY() + " " + look.getZ())));
        setInput.setMessage(Text.literal("Set INPUT chest to that block  [now: " + fmt(c.inputChest) + "]"));
        setOutput.setMessage(Text.literal("Set OUTPUT chest to that block  [now: " + fmt(c.outputChest) + "]"));
        stacks.setMessage(Text.literal("Emerald stacks taken: " + c.emeraldStacks));
    }
}
