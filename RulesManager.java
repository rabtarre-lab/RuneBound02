package me.settings;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.inventory.Book;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.time.Duration;
import java.util.*;

/**
 * Правила: книга при входе (игрок заморожен, пока не прочитает) и по команде /rules.
 * Сервер не видит, как игрок листает книгу, поэтому на последней странице есть кнопка
 * «Я прочитал(а)»: нажал, и книга закрывается, а игрок освобождается.
 */
public class RulesManager implements Listener, CommandExecutor {

    // тёмно-синие цвета: книга светлая, неоновый голубой на ней не виден
    private static final TextColor BA = TextColor.fromHexString("#1565A0");
    private static final TextColor BB = TextColor.fromHexString("#0E7C9B");
    private static final TextColor BC = TextColor.fromHexString("#0B3C75");
    private static final int PAGE_LINES = 13;
    private static final double CHARS_PER_LINE = 19.0;

    private record Section(String title, List<String> lines) {}

    private final SettingsPlugin plugin;
    private final QuestManager qm;
    private final Set<UUID> frozen = new HashSet<>();
    private final Map<UUID, BukkitTask> tasks = new HashMap<>();
    private final Map<UUID, BossBar> bars = new HashMap<>();
    private final Map<UUID, Long> started = new HashMap<>();
    private final List<Section> sections = new ArrayList<>();
    private List<String> welcome = List.of();
    private List<String> outro = List.of();
    private String bookTitle = "Правила сервера";
    private String author = "Администрация";

    public RulesManager(SettingsPlugin plugin, QuestManager qm) {
        this.plugin = plugin;
        this.qm = qm;
    }

    public void load() {
        File f = new File(plugin.getDataFolder(), "rules.yml");
        if (!f.exists()) plugin.saveResource("rules.yml", false);
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        bookTitle = y.getString("title", "Правила сервера");
        author = y.getString("author", "Администрация");
        welcome = y.getStringList("welcome");
        outro = y.getStringList("outro");
        sections.clear();
        for (Map<?, ?> m : y.getMapList("sections"))
            sections.add(new Section(Quest.str(m, "title", "Раздел"), Shop.strList(m.get("lines"))));
        plugin.getLogger().info("Разделов правил: " + sections.size());
    }

    // ===================================================================
    //  Книга
    // ===================================================================
    private Component nl() { return Component.newline(); }

    private Component head(String text) { return Gui.gradient(text, BA, BB, BC); }

    private Component black(String text) { return Component.text(text, NamedTextColor.BLACK); }

    private Component rule(String line) {
        int sp = line.indexOf(' ');
        if (sp > 0 && Character.isDigit(line.charAt(0)))
            return Component.text(line.substring(0, sp + 1), BA).append(black(line.substring(sp + 1)));
        return black(line);
    }

    private int rows(String s) { return Math.max(1, (int) Math.ceil(s.length() / CHARS_PER_LINE)); }

    private Component mark(boolean ok) {
        return Component.text(ok ? "✔" : "✘", ok ? NamedTextColor.DARK_GREEN : NamedTextColor.DARK_RED);
    }

    private Component cover() {
        Component c = Component.empty()
                .append(nl())
                .append(head("   ✦ ПРАВИЛА ✦")).append(nl())
                .append(head("      сервера")).append(nl())
                .append(nl());
        for (String w : welcome) c = c.append(black(w)).append(nl()).append(nl());
        return c.append(Component.text("Листай страницы ›", BA));
    }

    private List<Component> sectionPages(Section s) {
        List<Component> out = new ArrayList<>();
        Component cur = null;
        int used = 0, part = 0;
        for (String line : s.lines()) {
            int r = rows(line);
            if (cur == null || used + r > PAGE_LINES) {
                if (cur != null) out.add(cur);
                part++;
                cur = head("★ " + s.title() + (part > 1 ? " ›" : "")).append(nl()).append(nl());
                used = 2;
            }
            cur = cur.append(rule(line)).append(nl());
            used += r;
        }
        if (cur != null) out.add(cur);
        return out;
    }

    private Component accessPage(Player p) {
        Access a = qm.access;
        Component c = head("★ Доступ к чужому").append(nl()).append(nl());
        if (!a.enabled()) {
            return c.append(black("Ограничений на чужое нет. Но правила 2 и 3 действуют всегда."));
        }
        QData d = qm.data(p.getUniqueId());
        if (d.unlockedBreak && d.unlockedOpen) return c.append(black("Доступ к чужому у тебя уже открыт. Помни про правила 2 и 3."));
        c = c.append(black("Ломать и открывать чужое можно после заданий:")).append(nl());
        c = c.append(mark(d.accStone >= a.stone())).append(black(" Добудь " + a.stone() + " камня")).append(nl());
        c = c.append(mark(d.accWood >= a.wood())).append(black(" Добудь " + a.wood() + " дерева")).append(nl());
        c = c.append(mark(d.accIron >= a.iron())).append(black(" Добудь " + a.iron() + " железа")).append(nl());
        if (a.nether()) c = c.append(mark(d.accNether)).append(black(" Посети Незер (ад)")).append(nl());
        c = c.append(mark(d.playMinutes >= a.breakMin())).append(black(" " + a.breakMin() + " мин игры: ломать")).append(nl());
        c = c.append(mark(d.playMinutes >= a.openMin())).append(black(" " + a.openMin() + " мин игры: открывать")).append(nl());
        int pvp = plugin.getConfig().getInt("pvp.min-minutes", 10);
        if (pvp > 0) c = c.append(mark(d.playMinutes >= pvp)).append(black(" " + pvp + " мин игры: PvP"));
        return c;
    }

    private Component acceptButton(boolean inBook) {
        return Component.text("[ ✔ Я прочитал(а) ]", inBook ? NamedTextColor.DARK_GREEN : NamedTextColor.GREEN)
                .clickEvent(ClickEvent.runCommand("/rules accept"))
                .hoverEvent(HoverEvent.showText(Component.text("Нажми, чтобы продолжить игру")));
    }

    private Component outroPage(boolean button) {
        Component c = head("★ Готово").append(nl()).append(nl());
        for (String line : outro) c = c.append(black(line)).append(nl()).append(nl());
        if (button) c = c.append(acceptButton(true));
        return c;
    }

    private List<Component> pages(Player p, boolean button) {
        List<Component> pages = new ArrayList<>();
        pages.add(cover());
        for (Section s : sections) pages.addAll(sectionPages(s));
        pages.add(accessPage(p));
        pages.add(outroPage(button));
        return pages;
    }

    /** Обычное открытие по /rules: закрыть можно когда угодно. */
    public void openBook(Player p) { openBook(p, false); }

    private void openBook(Player p, boolean button) {
        p.openBook(Book.book(Component.text(bookTitle), Component.text(author), pages(p, button)));
    }

    // ===================================================================
    //  Принудительное чтение при входе
    // ===================================================================
    public void startForced(Player p) {
        FileConfiguration c = plugin.getConfig();
        if (!c.getBoolean("rules.enabled", true)) return;
        UUID id = p.getUniqueId();
        QData d = qm.data(id);
        if (d.rulesAccepted && !c.getBoolean("rules.show-every-join", false)) return;

        cleanup(id);
        frozen.add(id);
        started.put(id, System.currentTimeMillis());
        int minSec = Math.max(0, c.getInt("rules.min-seconds", 6));
        int maxSec = Math.max(30, c.getInt("rules.max-seconds", 300));

        BossBar bar = BossBar.bossBar(Gui.legacy("§eПрочитай правила"), 1f, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS);
        p.showBossBar(bar);
        bars.put(id, bar);
        Gui.msg(p, "§7Прочитай правила и нажми §a«Я прочитал(а)»§7 на последней странице. Пока этого не сделано, двигаться нельзя.");
        p.sendMessage(Component.empty().append(Gui.legacy("§8» "))
                .append(acceptButton(false))
                .append(Gui.legacy(" §8или команда §f/rules accept")));

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (p.isOnline() && frozen.contains(id)) openBook(p, true);
        }, 30L);

        BukkitTask t = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (!p.isOnline()) { cleanup(id); return; }
            long el = (System.currentTimeMillis() - started.getOrDefault(id, System.currentTimeMillis())) / 1000;
            if (el >= maxSec) { finish(p); return; } // страховка: чтобы никто не завис навсегда
            if (el < minSec) {
                bar.name(Gui.legacy("§eЧитай правила §8» §7подожди ещё " + (minSec - el) + " с"));
                bar.progress(Math.max(0f, Math.min(1f, el / (float) Math.max(1, minSec))));
            } else {
                bar.name(Gui.legacy("§aДолистай до конца и нажми «Я прочитал(а)»"));
                bar.progress(1f);
            }
        }, 50L, 20L);
        tasks.put(id, t);
    }

    private void accept(Player p) {
        UUID id = p.getUniqueId();
        if (!frozen.contains(id)) {
            Gui.msg(p, "§7Ты уже принял правила. Перечитать: §f/rules");
            return;
        }
        int minSec = Math.max(0, plugin.getConfig().getInt("rules.min-seconds", 6));
        long el = (System.currentTimeMillis() - started.getOrDefault(id, 0L)) / 1000;
        if (el < minSec) {
            Gui.sound(p, Sound.ENTITY_VILLAGER_NO, 1f);
            Gui.msg(p, "§cПодожди ещё §f" + (minSec - el) + " с §c— прочитай правила внимательно.");
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline() && frozen.contains(id)) openBook(p, true); }, 5L);
            return;
        }
        finish(p);
    }

    private void finish(Player p) {
        UUID id = p.getUniqueId();
        cleanup(id);
        p.closeInventory();
        QData d = qm.data(id);
        d.rulesAccepted = true;
        qm.markDirty();
        Gui.sound(p, Sound.ENTITY_PLAYER_LEVELUP, 1.2f);
        p.showTitle(Title.title(Gui.neon("Правила приняты"), Gui.legacy("§fПриятной игры!"),
                Title.Times.times(Duration.ofMillis(400), Duration.ofMillis(2000), Duration.ofMillis(600))));
        if (qm.access.enabled() && !(d.unlockedBreak && d.unlockedOpen)) qm.access.sendStatus(p, 0);
    }

    private void cleanup(UUID id) {
        BukkitTask t = tasks.remove(id);
        if (t != null) t.cancel();
        BossBar b = bars.remove(id);
        Player p = Bukkit.getPlayer(id);
        if (p != null && b != null) p.hideBossBar(b);
        frozen.remove(id);
        started.remove(id);
    }

    public void onQuit(Player p) { cleanup(p.getUniqueId()); }

    // ===================================================================
    //  Заморозка
    // ===================================================================
    private boolean frozen(Player p) { return frozen.contains(p.getUniqueId()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!frozen(e.getPlayer())) return;
        Location from = e.getFrom(), to = e.getTo();
        if (to == null) return;
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            Location t = from.clone();
            t.setYaw(to.getYaw());
            t.setPitch(to.getPitch());
            e.setTo(t);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBreak(BlockBreakEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlace(BlockPlaceEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteractEntity(PlayerInteractEntityEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrop(PlayerDropItemEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && frozen(p)) e.setCancelled(true);
    }

    // ===================================================================
    //  Команды /rules и /access
    // ===================================================================
    @Override
    public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (!(s instanceof Player p)) { s.sendMessage("Только для игроков."); return true; }
        if (c.getName().equalsIgnoreCase("access")) {
            qm.access.sendStatus(p, 0);
            return true;
        }
        if (a.length > 0 && a[0].equalsIgnoreCase("accept")) {
            accept(p);
            return true;
        }
        Gui.sound(p, Sound.ITEM_BOOK_PAGE_TURN, 1f);
        openBook(p);
        Gui.msg(p, "§7Правила открыты. Закрыть книгу можно в любой момент (§fEsc§7).");
        return true;
    }
}
