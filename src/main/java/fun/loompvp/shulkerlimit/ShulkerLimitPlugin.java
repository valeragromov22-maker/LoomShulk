package fun.loompvp.shulkerlimit;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.block.BlockState;
import org.bukkit.block.ShulkerBox;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LoomShulkerLimit (Folia):
 * 1) в инвентаре не больше N шалкеров и N мешков;
 * 2) заполненные шалкеры нельзя класть в сундуки / эндер-сундуки.
 * Все действия идут в потоке игрока (события и EntityScheduler), BukkitScheduler не используется.
 */
public final class ShulkerLimitPlugin extends JavaPlugin implements Listener, CommandExecutor {

    private static final String BYPASS = "shulkerlimit.bypass";
    private static final String ADMIN = "shulkerlimit.admin";
    private static final int SHULKER = 1;
    private static final int BUNDLE = 2;

    private final LegacyComponentSerializer legacy = LegacyComponentSerializer.builder()
            .character('&')
            .hexColors()
            .build();

    private final Map<UUID, Long> lastDeny = new ConcurrentHashMap<>();

    private volatile int shulkerLimit = 3;
    private volatile int bundleLimit = 3;
    private volatile Set<InventoryType> blocked = EnumSet.of(InventoryType.CHEST, InventoryType.ENDER_CHEST);
    private volatile boolean hopperBlock = true;
    private volatile boolean dropExcess = true;
    private volatile Sound denySound;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        load();
        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("shulkerlimit") != null) {
            getCommand("shulkerlimit").setExecutor(this);
        }
        getLogger().info("LoomShulkerLimit включён. Шалкеров: " + shulkerLimit + ", мешков: " + bundleLimit);
    }

    private void load() {
        reloadConfig();
        FileConfiguration c = getConfig();

        shulkerLimit = Math.max(0, c.getInt("limits.shulker-boxes", 3));
        bundleLimit = Math.max(0, c.getInt("limits.bundles", 3));
        dropExcess = c.getBoolean("drop-excess", true);
        hopperBlock = c.getBoolean("filled-shulkers.block-hoppers", true);

        Set<InventoryType> set = EnumSet.noneOf(InventoryType.class);
        for (String name : c.getStringList("filled-shulkers.blocked-containers")) {
            try {
                set.add(InventoryType.valueOf(name.trim().toUpperCase()));
            } catch (IllegalArgumentException e) {
                getLogger().warning("Неизвестный тип контейнера в конфиге: " + name);
            }
        }
        blocked = set;

        denySound = null;
        if (c.getBoolean("sound.enabled", true)) {
            try {
                denySound = Sound.sound(
                        Key.key(c.getString("sound.name", "entity.villager.no")),
                        Sound.Source.MASTER,
                        (float) c.getDouble("sound.volume", 1.0),
                        (float) c.getDouble("sound.pitch", 1.0));
            } catch (Exception e) {
                getLogger().warning("Неверное название звука в конфиге: " + e.getMessage());
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(ADMIN)) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            load();
            sender.sendMessage(msg("reloaded"));
        } else {
            sender.sendMessage(msg("usage"));
        }
        return true;
    }

    // ------------------------------------------------------------------ сообщения

    private static final Pattern GRADIENT =
            Pattern.compile("<g:#([0-9A-Fa-f]{6}):#([0-9A-Fa-f]{6})>(.*?)</g>", Pattern.DOTALL);

    private Component comp(String s) {
        return legacy.deserialize(expandGradients(s));
    }

    private String expandGradients(String s) {
        if (!s.contains("<g:")) {
            return s;
        }
        Matcher m = GRADIENT.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(gradient(m.group(3), m.group(1), m.group(2))));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String gradient(String text, String from, String to) {
        StringBuilder fmt = new StringBuilder();
        int i = 0;
        while (i + 1 < text.length() && text.charAt(i) == '&' && "lmnokLMNOK".indexOf(text.charAt(i + 1)) >= 0) {
            fmt.append(text, i, i + 2);
            i += 2;
        }
        String body = text.substring(i);
        int r1 = Integer.parseInt(from.substring(0, 2), 16);
        int g1 = Integer.parseInt(from.substring(2, 4), 16);
        int b1 = Integer.parseInt(from.substring(4, 6), 16);
        int r2 = Integer.parseInt(to.substring(0, 2), 16);
        int g2 = Integer.parseInt(to.substring(2, 4), 16);
        int b2 = Integer.parseInt(to.substring(4, 6), 16);
        int len = body.length();
        StringBuilder out = new StringBuilder();
        for (int k = 0; k < len; k++) {
            double t = len <= 1 ? 0.0 : (double) k / (len - 1);
            int r = (int) Math.round(r1 + (r2 - r1) * t);
            int g = (int) Math.round(g1 + (g2 - g1) * t);
            int b = (int) Math.round(b1 + (b2 - b1) * t);
            out.append(String.format("&#%02X%02X%02X", r, g, b)).append(fmt).append(body.charAt(k));
        }
        return out.toString();
    }

    private Component msg(String key, String... repl) {
        String s = getConfig().getString("messages.prefix", "")
                + getConfig().getString("messages." + key, "&cНет сообщения: " + key);
        for (int i = 0; i + 1 < repl.length; i += 2) {
            s = s.replace(repl[i], repl[i + 1]);
        }
        return comp(s);
    }

    /** Звук отказа + сообщение (не чаще, чем раз в cooldownMs, чтобы не спамить). */
    private void deny(Player p, long cooldownMs, String key, String... repl) {
        long now = System.currentTimeMillis();
        Long last = lastDeny.get(p.getUniqueId());
        if (last != null && now - last < cooldownMs) {
            return;
        }
        lastDeny.put(p.getUniqueId(), now);
        Sound snd = denySound;
        if (snd != null) {
            p.playSound(snd);
        }
        p.sendMessage(msg(key, repl));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        lastDeny.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ помощники

    /** 0 - обычный предмет, 1 - шалкер, 2 - мешок. */
    private static int kind(ItemStack item) {
        if (item == null) {
            return 0;
        }
        String n = item.getType().name();
        if (n.endsWith("SHULKER_BOX")) {
            return SHULKER;
        }
        if (n.equals("BUNDLE") || n.endsWith("_BUNDLE")) {
            return BUNDLE;
        }
        return 0;
    }

    private int limitOf(int kind) {
        return kind == SHULKER ? shulkerLimit : bundleLimit;
    }

    private String limitKey(int kind) {
        return kind == SHULKER ? "limit-shulker" : "limit-bundle";
    }

    /** Сколько предметов этого вида сейчас в инвентаре игрока (слоты, броня, вторая рука). */
    private int count(Player p, int kind) {
        int n = 0;
        for (ItemStack it : p.getInventory().getContents()) {
            if (it != null && kind(it) == kind) {
                n += it.getAmount();
            }
        }
        return n;
    }

    /** Шалкер, внутри которого есть хотя бы один предмет. */
    private boolean isFilledShulker(ItemStack item) {
        if (kind(item) != SHULKER || !item.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta instanceof BlockStateMeta bsm && bsm.hasBlockState()) {
            BlockState state = bsm.getBlockState();
            if (state instanceof ShulkerBox box) {
                for (ItemStack content : box.getInventory().getContents()) {
                    if (content != null && !content.getType().isAir()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isPlaceAction(InventoryAction a) {
        return a == InventoryAction.PLACE_ALL
                || a == InventoryAction.PLACE_SOME
                || a == InventoryAction.PLACE_ONE
                || a == InventoryAction.SWAP_WITH_CURSOR;
    }

    // ------------------------------------------------------------------ подбор с земли

    @EventHandler(ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player p) || p.hasPermission(BYPASS)) {
            return;
        }
        ItemStack stack = e.getItem().getItemStack();
        int kind = kind(stack);
        if (kind == 0) {
            return;
        }
        int limit = limitOf(kind);
        if (count(p, kind) + stack.getAmount() > limit) {
            e.setCancelled(true);
            deny(p, 3000L, limitKey(kind), "%limit%", String.valueOf(limit));
        }
    }

    // ------------------------------------------------------------------ клики в инвентаре

    @EventHandler(ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p) || p.hasPermission(BYPASS)) {
            return;
        }

        Inventory top = e.getInventory();
        int raw = e.getRawSlot();
        boolean inTop = raw >= 0 && raw < top.getSize();
        ItemStack cursor = e.getCursor();
        ItemStack current = e.getCurrentItem();
        InventoryAction action = e.getAction();
        ClickType click = e.getClick();

        // предмет, который меняется местами через цифровую клавишу или клавишу второй руки
        ItemStack other = null;
        if (click == ClickType.NUMBER_KEY && e.getHotbarButton() >= 0) {
            other = p.getInventory().getItem(e.getHotbarButton());
        } else if (click == ClickType.SWAP_OFFHAND) {
            other = p.getInventory().getItemInOffHand();
        }

        // 1) заполненный шалкер нельзя класть в запрещённые контейнеры (сундук, эндер-сундук ...)
        if (blocked.contains(top.getType())) {
            boolean bad = false;
            if (inTop) {
                if (isPlaceAction(action) && isFilledShulker(cursor)) {
                    bad = true;
                }
                if (other != null && isFilledShulker(other)) {
                    bad = true;
                }
            } else if (action == InventoryAction.MOVE_TO_OTHER_INVENTORY && isFilledShulker(current)) {
                bad = true; // shift-клик из инвентаря игрока в контейнер
            }
            if (bad) {
                e.setCancelled(true);
                deny(p, 600L, "filled-denied");
                return;
            }
        }

        // 2) лимит: предмет попадает в инвентарь игрока
        int incoming = 0;
        int outgoing = 0;
        if (inTop) {
            if (action == InventoryAction.MOVE_TO_OTHER_INVENTORY) {
                incoming = kind(current); // shift-клик из контейнера / результата крафта
            } else if (other != null) {
                incoming = kind(current);
                outgoing = kind(other);
            }
        } else if (raw >= 0 && top.getType() != InventoryType.CRAFTING && isPlaceAction(action)) {
            incoming = kind(cursor); // положил предмет с курсора в свой инвентарь, пока открыт контейнер
            if (action == InventoryAction.SWAP_WITH_CURSOR) {
                outgoing = kind(current);
            }
        }
        if (incoming != 0 && incoming != outgoing) {
            int limit = limitOf(incoming);
            if (count(p, incoming) >= limit) {
                e.setCancelled(true);
                deny(p, 600L, limitKey(incoming), "%limit%", String.valueOf(limit));
                return;
            }
        }

        // 3) страховка: после любого действия с шалкерами / мешками проверяем инвентарь ещё раз
        if (kind(current) != 0 || kind(cursor) != 0 || (other != null && kind(other) != 0)) {
            scheduleEnforce(p);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player p) || p.hasPermission(BYPASS)) {
            return;
        }
        ItemStack cursor = e.getOldCursor();
        Inventory top = e.getInventory();
        if (blocked.contains(top.getType()) && isFilledShulker(cursor)) {
            for (int raw : e.getRawSlots()) {
                if (raw < top.getSize()) {
                    e.setCancelled(true);
                    deny(p, 600L, "filled-denied");
                    return;
                }
            }
        }
        if (kind(cursor) != 0) {
            scheduleEnforce(p);
        }
    }

    // ------------------------------------------------------------------ воронки

    @EventHandler(ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent e) {
        if (!hopperBlock || kind(e.getItem()) != SHULKER) {
            return;
        }
        if (blocked.contains(e.getDestination().getType()) && isFilledShulker(e.getItem())) {
            e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------ страховка

    private void scheduleEnforce(Player p) {
        if (!dropExcess) {
            return;
        }
        p.getScheduler().runDelayed(this, task -> enforce(p), null, 1L);
    }

    /** Если лимит всё-таки превышен, лишние предметы выбрасываются рядом с игроком. */
    private void enforce(Player p) {
        if (!dropExcess || !p.isOnline() || p.hasPermission(BYPASS)) {
            return;
        }
        for (int kind = SHULKER; kind <= BUNDLE; kind++) {
            int limit = limitOf(kind);
            int over = count(p, kind) - limit;
            if (over <= 0) {
                continue;
            }
            PlayerInventory inv = p.getInventory();
            ItemStack[] contents = inv.getContents();
            boolean dropped = false;
            for (int slot = contents.length - 1; slot >= 0 && over > 0; slot--) {
                ItemStack it = contents[slot];
                if (it == null || kind(it) != kind) {
                    continue;
                }
                int take = Math.min(it.getAmount(), over);
                ItemStack out = it.clone();
                out.setAmount(take);
                if (take >= it.getAmount()) {
                    inv.setItem(slot, null);
                } else {
                    ItemStack reduced = it.clone();
                    reduced.setAmount(it.getAmount() - take);
                    inv.setItem(slot, reduced);
                }
                Item item = p.getWorld().dropItemNaturally(p.getLocation(), out);
                item.setPickupDelay(100);
                over -= take;
                dropped = true;
            }
            if (dropped) {
                p.sendMessage(msg(kind == SHULKER ? "excess-shulker" : "excess-bundle",
                        "%limit%", String.valueOf(limit)));
            }
        }
    }
}
