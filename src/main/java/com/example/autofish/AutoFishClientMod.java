package com.example.autofish;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEventListener;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

public class AutoFishClientMod implements ClientModInitializer, SoundEventListener {

    private static final String SPLASH_SOUND = "entity.fishing_bobber.splash";
    private static final int CAST_GRACE_TICKS = 60;     // wait for the server to spawn the bobber
    private static final int SWITCH_DELAY_TICKS = 6;    // wait after changing rods
    private static final int SETTLE_TICKS = 30;         // motion check starts after this long in water

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private enum Mode {
        SOUND("Sadece Ses"), MOTION("Sadece Hareket"), HYBRID("Hibrit");

        final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    private enum State { WAITING, REEL_PENDING, CAST_PENDING }

    private static final class Config {
        Mode mode = Mode.HYBRID;
        double soundDistance = 2.5;
        double motionThreshold = 0.12; // blocks/tick, only editable in the JSON file
        int reelDelayMs = 300;
        int recastDelayMs = 900;
        int jitterMs = 100;
        boolean durabilityProtection = true;
        int minDurability = 5;
        int timeoutSeconds = 35;
        String customSounds = "block.note_block.pling";
        double customSoundDistance = 8.0;
        boolean humanize = true;
        int missChancePercent = 8;
        int longPauseChancePercent = 6;
        int longPauseMaxSeconds = 12;
        boolean debug = true; // shows live status in the action bar; set false in the JSON when done

        Config copy() {
            return GSON.fromJson(GSON.toJson(this), Config.class);
        }

        void sanitize() {
            if (mode == null) mode = Mode.HYBRID;
            soundDistance = Math.clamp(soundDistance, 1.0, 5.0);
            motionThreshold = Math.clamp(motionThreshold, 0.05, 0.5);
            reelDelayMs = Math.clamp(reelDelayMs, 0, 2000);
            recastDelayMs = Math.clamp(recastDelayMs, 250, 5000);
            jitterMs = Math.clamp(jitterMs, 0, 500);
            minDurability = Math.clamp(minDurability, 1, 60);
            timeoutSeconds = Math.clamp(timeoutSeconds, 10, 120);
            if (customSounds == null) customSounds = "";
            customSoundDistance = Math.clamp(customSoundDistance, 1.0, 32.0);
            missChancePercent = Math.clamp(missChancePercent, 0, 50);
            longPauseChancePercent = Math.clamp(longPauseChancePercent, 0, 40);
            longPauseMaxSeconds = Math.clamp(longPauseMaxSeconds, 3, 60);
        }
    }

    private static final Field BITING_FIELD = findBitingField();

    private Config config = new Config();
    private Path configPath;
    private KeyMapping toggleKey;
    private KeyMapping settingsKey;

    private boolean enabled;
    private boolean soundListenerRegistered;
    private State state = State.CAST_PENDING;
    private InteractionHand rodHand = InteractionHand.MAIN_HAND;
    private long tick;
    private long dueTick;
    private long castTick;
    private int waterTicks;
    private String lastSound = "-";
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private double minVy;
    private boolean prevBiting;
    private boolean hookGoneLogged;
    private long lastSpikeTick = -100;

    @Override
    public void onInitializeClient() {
        configPath = FabricLoader.getInstance().getConfigDir().resolve("autofish.json");
        loadConfig();

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "AutoFish: Aç/Kapat", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, KeyMapping.Category.MISC));
        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "AutoFish: Ayarlar", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, KeyMapping.Category.MISC));

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("autofish", "debug_log"),
                (graphics, deltaTracker) -> renderLog(graphics));
    }

    // ---------------------------------------------------------------- tick loop

    private void onTick(Minecraft client) {
        // The sound manager does not exist yet while mods are initializing.
        if (!soundListenerRegistered) {
            client.getSoundManager().addListener(this);
            soundListenerRegistered = true;
        }

        while (toggleKey.consumeClick()) {
            toggle(client);
        }
        while (settingsKey.consumeClick()) {
            client.gui.setScreen(new SettingsScreen());
        }

        if (!enabled) return;

        LocalPlayer player = client.player;
        if (player == null || client.level == null || client.gameMode == null || !player.isAlive()) {
            enabled = false;
            return;
        }
        if (client.isPaused()) return;

        tick++;
        switch (state) {
            case WAITING -> tickWaiting(client, player);
            case REEL_PENDING -> {
                if (tick >= dueTick) {
                    if (player.fishing != null) useRod(client, player);
                    log("ÇEKİLDİ");
                    scheduleCast(config.recastDelayMs);
                }
            }
            case CAST_PENDING -> {
                if (tick >= dueTick) cast(client, player);
            }
        }
    }

    private void tickWaiting(Minecraft client, LocalPlayer player) {
        FishingHook hook = player.fishing;

        if (hook == null || hook.isRemoved()) {
            waterTicks = 0;
            if (!hookGoneLogged) {
                log("kanca yok (t=" + sinceCast() + ")");
                hookGoneLogged = true;
            }
            if (tick - castTick > CAST_GRACE_TICKS) scheduleCast(config.recastDelayMs);
            return;
        }
        hookGoneLogged = false;

        // Covers both "no bite" and "bobber stuck outside water".
        if (tick - castTick > config.timeoutSeconds * 20L) {
            log("ZAMAN AŞIMI, olta çekiliyor");
            useRod(client, player);
            scheduleCast(config.recastDelayMs);
            return;
        }

        double vy = hook.getDeltaMovement().y;
        boolean biting = isBiting(hook);
        boolean inWater = hook.isInWater();
        minVy = Math.min(minVy, vy);

        if (inWater && waterTicks == 0) {
            log("suya girdi " + pos(hook) + " t=" + sinceCast());
        }
        if (biting != prevBiting) {
            log("ısırma " + (biting ? "BAŞLADI" : "BİTTİ") + " t=" + sinceCast() + " vy=" + fmt(vy));
            prevBiting = biting;
        }
        if (vy < -0.08 && tick - lastSpikeTick > 5) {
            log("vy düştü " + fmt(vy) + " su=" + yn(inWater) + " t=" + sinceCast());
            lastSpikeTick = tick;
        }
        if (tick % 20 == 0) {
            log("t=" + sinceCast() + " su=" + yn(inWater) + " ısırma=" + yn(biting)
                    + " vy=" + fmt(vy) + " min=" + fmt(minVy) + " ses=" + lastSound);
            minVy = 0;
            lastSound = "-";
        }

        // The bite flag the server syncs to the client: works without sound, in every mode.
        if (biting) {
            onBite("sunucu verisi");
            return;
        }

        // Do not reset: a floating bobber can leave the water for a tick while bobbing.
        if (waterTicks > 0 || inWater) waterTicks++;

        if (config.mode != Mode.SOUND
                && waterTicks > SETTLE_TICKS
                && vy < -config.motionThreshold) {
            onBite("hareket");
        }
    }

    // ---------------------------------------------------------------- detection

    private static Field findBitingField() {
        try {
            Field field = FishingHook.class.getDeclaredField("biting");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("[AutoFish] Bite flag not available: " + e);
            return null;
        }
    }

    private static boolean isBiting(FishingHook hook) {
        try {
            return BITING_FIELD != null && BITING_FIELD.getBoolean(hook);
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    @Override
    public void onPlaySound(SoundInstance sound, WeighedSoundEvents soundEvents, float range) {
        if (!enabled || state != State.WAITING) return;
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null || player.fishing == null) return;

        FishingHook hook = player.fishing;
        double dx = sound.getX() - hook.getX();
        double dy = sound.getY() - hook.getY();
        double dz = sound.getZ() - hook.getZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);

        Identifier id = sound.getIdentifier();
        String path = id.getPath();
        boolean custom = matchesCustomSound(id);

        if (config.debug && (custom || (dist <= 8.0 && (path.contains("splash") || path.contains("fishing")
                || path.contains("bobber") || dist <= config.soundDistance)))) {
            lastSound = path + "@" + fmt(dist);
            log("ses " + path + " mesafe=" + fmt(dist) + " t=" + sinceCast());
        }

        if (config.mode == Mode.MOTION) return;
        if (SPLASH_SOUND.equals(path) && dist <= config.soundDistance) {
            onBite("ses");
        } else if (custom && dist <= config.customSoundDistance) {
            onBite("özel ses");
        }
    }

    private boolean matchesCustomSound(Identifier id) {
        String full = id.toString();
        String path = id.getPath();
        for (String entry : config.customSounds.split(",")) {
            String name = entry.trim().toLowerCase(Locale.ROOT);
            if (!name.isEmpty() && (name.equals(path) || name.equals(full))) return true;
        }
        return false;
    }

    private void onBite(String source) {
        if (state != State.WAITING) return; // sound and motion may both fire
        state = State.REEL_PENDING;
        dueTick = tick + delayTicks(config.reelDelayMs);
        if (config.humanize && ThreadLocalRandom.current().nextInt(100) < config.missChancePercent) {
            // Reel after the nibble is over (vanilla nibbles last 1-2 s), like a distracted player.
            long extraMs = ThreadLocalRandom.current().nextLong(2500, 3501);
            dueTick += Math.round(extraMs / 50.0);
            log("KAÇIRMA: geç çekilecek (+" + fmt(extraMs / 1000.0) + "s)");
        }
        LocalPlayer player = Minecraft.getInstance().player;
        log("ALGILANDI (" + source + ") t=" + sinceCast());
        if (player != null) message(player, "AutoFish: balık algılandı (" + source + ")");
    }

    // ---------------------------------------------------------------- actions

    private void toggle(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null) return;

        if (enabled) {
            enabled = false;
            message(player, "AutoFish: KAPALI");
            return;
        }

        if (!hasUsableRod(player)) {
            message(player, "AutoFish: Kullanılabilir olta yok");
            return;
        }

        enabled = true;
        waterTicks = 0;
        if (player.fishing != null) {
            state = State.WAITING;
            castTick = tick;
        } else {
            state = State.CAST_PENDING;
            dueTick = tick + 5;
        }
        message(player, "AutoFish: AÇIK (v1.4)");
    }

    private void cast(Minecraft client, LocalPlayer player) {
        waterTicks = 0;
        if (player.fishing != null) { // line is already out
            state = State.WAITING;
            castTick = tick;
            return;
        }
        if (!prepareRod(client, player)) return;

        useRod(client, player);
        state = State.WAITING;
        castTick = tick;
        minVy = 0;
        prevBiting = false;
        hookGoneLogged = false;
        log("ATIŞ");
    }

    private void scheduleCast(int delayMs) {
        state = State.CAST_PENDING;
        waterTicks = 0;
        long ticks = Math.max(5, delayTicks(delayMs));
        if (config.humanize && ThreadLocalRandom.current().nextInt(100) < config.longPauseChancePercent) {
            long extraMs = ThreadLocalRandom.current().nextLong(3000, config.longPauseMaxSeconds * 1000L + 1);
            ticks += Math.round(extraMs / 50.0);
            log("uzun mola " + fmt(extraMs / 1000.0) + "s");
        }
        dueTick = tick + ticks;
    }

    private void useRod(Minecraft client, LocalPlayer player) {
        if (!(player.getItemInHand(rodHand).getItem() instanceof FishingRodItem)) return;
        client.gameMode.useItem(player, rodHand);
        player.swing(rodHand);
    }

    // ---------------------------------------------------------------- rods

    private boolean isUsableRod(ItemStack stack) {
        if (!(stack.getItem() instanceof FishingRodItem)) return false;
        if (!config.durabilityProtection || !stack.isDamageableItem()) return true;
        return stack.getMaxDamage() - stack.getDamageValue() > config.minDurability;
    }

    private boolean hasUsableRod(LocalPlayer player) {
        if (isUsableRod(player.getOffhandItem())) return true;
        for (int slot = 0; slot < 36; slot++) {
            if (isUsableRod(player.getInventory().getItem(slot))) return true;
        }
        return false;
    }

    /** Returns true if a rod is ready now; otherwise switches rods or stops the mod. */
    private boolean prepareRod(Minecraft client, LocalPlayer player) {
        if (isUsableRod(player.getMainHandItem())) {
            rodHand = InteractionHand.MAIN_HAND;
            return true;
        }
        if (isUsableRod(player.getOffhandItem())) {
            rodHand = InteractionHand.OFF_HAND;
            return true;
        }
        for (int slot = 0; slot < 9; slot++) {
            if (isUsableRod(player.getInventory().getItem(slot))) {
                player.getInventory().setSelectedSlot(slot);
                dueTick = tick + SWITCH_DELAY_TICKS;
                return false;
            }
        }
        // Main inventory: swap into the selected hotbar slot (menu slots 9-35 match inventory slots).
        if (player.containerMenu == player.inventoryMenu) {
            for (int slot = 9; slot < 36; slot++) {
                if (isUsableRod(player.getInventory().getItem(slot))) {
                    client.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot,
                            player.getInventory().getSelectedSlot(), ContainerInput.SWAP, player);
                    dueTick = tick + SWITCH_DELAY_TICKS;
                    return false;
                }
            }
        } else if (hasUsableRod(player)) {
            dueTick = tick + 20; // a container is open: try again later
            return false;
        }
        enabled = false;
        message(player, "AutoFish: KAPALI (kullanılabilir olta kalmadı)");
        return false;
    }

    // ---------------------------------------------------------------- helpers

    private long delayTicks(int baseMs) {
        int jitter = config.jitterMs == 0 ? 0
                : ThreadLocalRandom.current().nextInt(-config.jitterMs, config.jitterMs + 1);
        return Math.round(Math.max(0, baseMs + jitter) / 50.0);
    }

    private void log(String line) {
        if (!config.debug) return;
        logLines.addLast(line);
        while (logLines.size() > 15) logLines.removeFirst();
    }

    private String sinceCast() {
        return String.format(Locale.ROOT, "%.1fs", (tick - castTick) / 20.0);
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static String yn(boolean value) {
        return value ? "evet" : "hayır";
    }

    private static String pos(FishingHook hook) {
        return "(" + Math.round(hook.getX() * 10) / 10.0 + ", " + Math.round(hook.getY() * 10) / 10.0
                + ", " + Math.round(hook.getZ() * 10) / 10.0 + ")";
    }

    private void renderLog(GuiGraphicsExtractor graphics) {
        if (!config.debug || logLines.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        int y = mc.getWindow().getGuiScaledHeight() - 130 - logLines.size() * 10;
        for (String line : logLines) {
            int color = 0xFFDDDDDD;
            if (line.startsWith("ALGILANDI")) color = 0xFF55FF55;
            else if (line.startsWith("ZAMAN") || line.startsWith("kanca yok")) color = 0xFFFF5555;
            else if (line.startsWith("ısırma") || line.startsWith("vy düştü") || line.startsWith("ses ")) color = 0xFFFFFF55;
            else if (line.startsWith("ATIŞ") || line.startsWith("ÇEKİLDİ") || line.startsWith("suya")) color = 0xFF55FFFF;
            graphics.text(mc.font, line, 4, y, color);
            y += 10;
        }
    }

    private static void message(LocalPlayer player, String text) {
        player.sendOverlayMessage(Component.literal(text));
    }

    private void loadConfig() {
        if (Files.exists(configPath)) {
            try {
                Config loaded = GSON.fromJson(Files.readString(configPath, StandardCharsets.UTF_8), Config.class);
                if (loaded != null) config = loaded;
            } catch (IOException | RuntimeException e) {
                System.err.println("[AutoFish] Config could not be read, using defaults: " + e);
                config.sanitize();
                return; // keep the broken file so the user can fix it
            }
        }
        config.sanitize();
        saveConfig();
    }

    private void saveConfig() {
        try {
            Files.createDirectories(configPath.getParent());
            Files.writeString(configPath, GSON.toJson(config), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[AutoFish] Config could not be saved: " + e);
        }
    }

    // ---------------------------------------------------------------- GUI

    private final class SettingsScreen extends Screen {
        private static final int WIDGET_W = 160;
        private static final String[] TABS = {"Algılama", "Zamanlama", "Koruma", "Gerçekçilik"};

        private record Row(int y, List<String> lines) {}

        private final Config draft = config.copy(); // ESC discards changes
        private final List<Row> rows = new ArrayList<>();
        private int page;
        private int top;
        private int x0;
        private int totalW;
        private int rowY;

        SettingsScreen() {
            super(Component.literal("AutoFish Ayarları"));
        }

        @Override
        protected void init() {
            rows.clear();
            totalW = Math.min(width - 16, 430);
            x0 = (width - totalW) / 2;
            top = Math.max(4, (height - 262) / 2);

            int tabW = (totalW - 6) / 4;
            for (int i = 0; i < TABS.length; i++) {
                final int index = i;
                Button tab = Button.builder(Component.literal(TABS[i]), button -> {
                    page = index;
                    rebuildWidgets();
                }).bounds(x0 + i * (tabW + 2), top + 12, tabW, 20).build();
                tab.active = i != page;
                addRenderableWidget(tab);
            }

            rowY = top + 38;
            switch (page) {
                case 0 -> pageDetection();
                case 1 -> pageTiming();
                case 2 -> pageProtection();
                default -> pageHuman();
            }

            addRenderableWidget(Button.builder(Component.literal("Kaydet ve Kapat"), button -> {
                draft.sanitize();
                config = draft;
                saveConfig();
                onClose();
            }).bounds(x0 + (totalW - 200) / 2, rowY + 2, 200, 20).build());
        }

        private void pageDetection() {
            int y = row("Balığı neyle anlayacağı. Ses: sunucu sesleri. Hareket: şamandıranın batışı. "
                    + "Hibrit: ikisi de (önerilir). Sunucunun ısırma verisi her modda ayrıca okunur.");
            addRenderableWidget(Button.builder(modeText(), button -> {
                draft.mode = Mode.values()[(draft.mode.ordinal() + 1) % Mode.values().length];
                button.setMessage(modeText());
            }).bounds(x0, y, WIDGET_W, 20).build());

            y = row("Normal 'splash' sesinin şamandıraya en fazla bu kadar yakın olması gerekir. "
                    + "Başka oyuncuların sesine karışmayı önler. Düşük = katı, yüksek = toleranslı.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 10, 50, 1,
                    (int) Math.round(draft.soundDistance * 10),
                    v -> "Ses mesafesi: " + v / 10.0, v -> draft.soundDistance = v / 10.0));

            y = row("Balık anında sunucunun çaldığı özel sesler, virgülle ayır. Bu sunucuda: "
                    + "block.note_block.pling. Ses adını hata ayıklama listesinden öğrenebilirsin.");
            EditBox box = new EditBox(font, x0, y, WIDGET_W, 20, Component.literal("Özel sesler"));
            box.setMaxLength(200);
            box.setValue(draft.customSounds);
            box.setResponder(value -> draft.customSounds = value);
            addRenderableWidget(box);

            y = row("Özel sesin şamandıradan en fazla kaç blok uzakta çalınabileceği. "
                    + "Sunucu sesi şamandıraya uzak bir yerde çalıyorsa bu değeri yükselt.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 1, 32, 1,
                    (int) Math.round(draft.customSoundDistance),
                    v -> "Özel ses mesafesi: " + v, v -> draft.customSoundDistance = v));
        }

        private void pageTiming() {
            int y = row("Balık algılandıktan kaç ms sonra olta çekilir. İnsan tepkisi yaklaşık "
                    + "250-600 ms'dir. Çok uzun olursa balık kaçar.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 0, 2000, 50, draft.reelDelayMs,
                    v -> "Çekme gecikmesi: " + v + " ms", v -> draft.reelDelayMs = v));

            y = row("Oltayı çektikten sonra tekrar atmadan önceki bekleme. En az 250 ms. "
                    + "İnsan gibi görünmek için 800-1500 ms uygundur.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 250, 5000, 50, draft.recastDelayMs,
                    v -> "Tekrar atma: " + v + " ms", v -> draft.recastDelayMs = v));

            y = row("Tüm gecikmelere her seferinde eklenen veya çıkarılan rastgele fark (±). "
                    + "Her atışı birbirinden farklı yapar. 0 = hep aynı süre.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 0, 500, 50, draft.jitterMs,
                    v -> "Rastgele sapma: ±" + v + " ms", v -> draft.jitterMs = v));

            y = row("Bu süre içinde balık gelmezse (ya da şamandıra karada sıkışırsa) olta "
                    + "çekilip yeniden atılır.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 10, 120, 1, draft.timeoutSeconds,
                    v -> "Timeout: " + v + " sn", v -> draft.timeoutSeconds = v));
        }

        private void pageProtection() {
            int y = row("Açıkken dayanıklılığı sınırın altına düşen olta kullanılmaz. Başka olta "
                    + "aranır (el, hotbar, envanter); hiç yoksa mod kendiliğinden durur.");
            addRenderableWidget(Button.builder(protectionText(), button -> {
                draft.durabilityProtection = !draft.durabilityProtection;
                button.setMessage(protectionText());
            }).bounds(x0, y, WIDGET_W, 20).build());

            y = row("Kalan dayanıklılık bu değere eşit veya daha az olunca olta kullanılmaz. "
                    + "Oltanın kırılmaması için 5-10 önerilir.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 1, 60, 1, draft.minDurability,
                    v -> "Minimum dayanıklılık: " + v, v -> draft.minDurability = v));

            y = row("Ekranın solunda son 15 olayı (ısırma, ses, vy, atış...) gösterir. "
                    + "Ayar yaparken aç, işin bitince kapat.");
            addRenderableWidget(Button.builder(debugText(), button -> {
                draft.debug = !draft.debug;
                button.setMessage(debugText());
            }).bounds(x0, y, WIDGET_W, 20).build());
        }

        private void pageHuman() {
            int y = row("Aşağıdaki insan davranışlarını açıp kapatır. Kapalıyken bot her balığı "
                    + "aynı kusursuz sürede yakalar.");
            addRenderableWidget(Button.builder(humanText(), button -> {
                draft.humanize = !draft.humanize;
                button.setMessage(humanText());
            }).bounds(x0, y, WIDGET_W, 20).build());

            y = row("Balıkların bu yüzdesi bilerek geç çekilir ve kaçırılır, dikkati dağılan "
                    + "oyuncu gibi. 0 = hiç kaçırma. Balık verimini düşürür.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 0, 50, 1, draft.missChancePercent,
                    v -> "Balık kaçırma: %" + v, v -> draft.missChancePercent = v));

            y = row("Her atıştan önce bu olasılıkla uzun bir mola verilir, oyalanan oyuncu gibi. "
                    + "0 = hiç mola yok.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 0, 40, 1, draft.longPauseChancePercent,
                    v -> "Uzun mola şansı: %" + v, v -> draft.longPauseChancePercent = v));

            y = row("Uzun molanın en fazla süresi. Mola süresi 3 sn ile bu değer arasında "
                    + "rastgele seçilir.");
            addRenderableWidget(new IntSlider(x0, y, WIDGET_W, 3, 60, 1, draft.longPauseMaxSeconds,
                    v -> "Uzun mola üst sınırı: " + v + " sn", v -> draft.longPauseMaxSeconds = v));
        }

        /** Reserves a row, stores the wrapped description to its right and returns the row's y. */
        private int row(String description) {
            List<String> lines = wrap(description, totalW - WIDGET_W - 8);
            int y = rowY;
            rows.add(new Row(y, lines));
            rowY += Math.max(24, lines.size() * 9 + 6);
            return y;
        }

        private List<String> wrap(String text, int maxWidth) {
            List<String> out = new ArrayList<>();
            StringBuilder line = new StringBuilder();
            for (String word : text.split(" ")) {
                String candidate = line.isEmpty() ? word : line + " " + word;
                if (font.width(candidate) > maxWidth && !line.isEmpty()) {
                    out.add(line.toString());
                    line = new StringBuilder(word);
                } else {
                    line = new StringBuilder(candidate);
                }
            }
            if (!line.isEmpty()) out.add(line.toString());
            return out;
        }

        private Component modeText() {
            return Component.literal("Algılama: " + draft.mode.label);
        }

        private Component protectionText() {
            return Component.literal("Dayanıklılık koruması: " + (draft.durabilityProtection ? "Açık" : "Kapalı"));
        }

        private Component debugText() {
            return Component.literal("Hata ayıklama listesi: " + (draft.debug ? "Açık" : "Kapalı"));
        }

        private Component humanText() {
            return Component.literal("İnsan gibi davran: " + (draft.humanize ? "Açık" : "Kapalı"));
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            graphics.centeredText(font, title, width / 2, top, 0xFFFFFFFF);
            for (Row row : rows) {
                for (int i = 0; i < row.lines().size(); i++) {
                    graphics.text(font, row.lines().get(i), x0 + WIDGET_W + 8, row.y() + 1 + i * 9, 0xFFAAAAAA);
                }
            }
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public void onClose() {
            Minecraft.getInstance().gui.setScreen(null);
        }
    }

    private static final class IntSlider extends AbstractSliderButton {
        private final int min;
        private final int max;
        private final int step;
        private final IntFunction<String> label;
        private final IntConsumer setter;

        IntSlider(int x, int y, int width, int min, int max, int step, int current,
                  IntFunction<String> label, IntConsumer setter) {
            super(x, y, width, 20, Component.empty(),
                    (Math.clamp(current, min, max) - min) / (double) (max - min));
            this.min = min;
            this.max = max;
            this.step = step;
            this.label = label;
            this.setter = setter;
            updateMessage();
        }

        private int current() {
            int raw = (int) Math.round(value * (max - min));
            return Math.min(max, min + Math.round(raw / (float) step) * step);
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal(label.apply(current())));
        }

        @Override
        protected void applyValue() {
            setter.accept(current());
        }
    }
}
