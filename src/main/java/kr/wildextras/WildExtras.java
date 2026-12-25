package kr.wildextras;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 야생서버 추가 기능 (LandClaim 플러그인과 같이 사용)
 * 1) /땅팔기 : 내가 서 있는 땅이 내 땅이면 팔고 철 주괴를 돌려받음
 * 2) 자동 재심기 : 다 자란 작물을 우클릭하면 수확하고 바로 다시 심음
 */
public class WildExtras extends JavaPlugin implements Listener, CommandExecutor {

    private static final String PREFIX = "§a[야생] §f";
    /** LandClaim의 땅 크기와 같은 값 (2 = 2x2 = 4청크) */
    private static final int PLOT_CHUNKS = 2;

    /** 작물 블록 → 다시 심을 때 쓰는 씨앗(아이템) */
    private static final Map<Material, Material> SEEDS = Map.of(
            Material.WHEAT, Material.WHEAT_SEEDS,
            Material.CARROTS, Material.CARROT,
            Material.POTATOES, Material.POTATO,
            Material.BEETROOTS, Material.BEETROOT_SEEDS,
            Material.NETHER_WART, Material.NETHER_WART);

    private record Pending(String world, int px, int pz, long expiresAt) {}

    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private YamlConfiguration settings;

    @Override
    public void onEnable() {
        loadSettings();
        Bukkit.getPluginManager().registerEvents(this, this);
        getCommand("땅팔기").setExecutor(this);
        getLogger().info("WildExtras 켜짐: /땅팔기 + 자동 재심기");
        if (Bukkit.getPluginManager().getPlugin("LandClaim") == null) {
            getLogger().warning("LandClaim 플러그인이 없어서 /땅팔기는 쓸 수 없어요. (자동 재심기는 작동해요)");
        }
    }

    private void loadSettings() {
        getDataFolder().mkdirs();
        File f = new File(getDataFolder(), "settings.yml");
        settings = YamlConfiguration.loadConfiguration(f);
        settings.addDefault("refund.iron", 15);
        settings.addDefault("confirm-seconds", 30);
        settings.addDefault("auto-replant", true);
        settings.options().copyDefaults(true);
        try {
            settings.save(f);
        } catch (IOException ex) {
            getLogger().warning("settings.yml 저장 실패: " + ex.getMessage());
        }
    }

    // ---------- LandClaim 땅 목록 읽기/지우기 (리플렉션) ----------
    private Plugin landClaim() {
        Plugin lc = Bukkit.getPluginManager().getPlugin("LandClaim");
        return (lc != null && lc.isEnabled()) ? lc : null;
    }

    @SuppressWarnings("unchecked")
    private Map<Object, Object> landMap(Plugin lc) throws ReflectiveOperationException {
        Field f = lc.getClass().getDeclaredField("plots");
        f.setAccessible(true);
        return (Map<Object, Object>) f.get(lc);
    }

    private Object call(Object o, String name) throws ReflectiveOperationException {
        Method m = o.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(o);
    }

    private int plotCoord(int blockCoord) {
        return Math.floorDiv(blockCoord >> 4, PLOT_CHUNKS);
    }

    /** 땅 목록에서 해당 칸의 항목 찾기 (없으면 null) */
    private Map.Entry<Object, Object> findPlot(Plugin lc, String world, int px, int pz)
            throws ReflectiveOperationException {
        for (Map.Entry<Object, Object> e : landMap(lc).entrySet()) {
            Object key = e.getKey();
            if (world.equals(call(key, "world"))
                    && ((Number) call(key, "x")).intValue() == px
                    && ((Number) call(key, "z")).intValue() == pz) {
                return e;
            }
        }
        return null;
    }

    private String rangeText(int px, int pz) {
        int size = PLOT_CHUNKS * 16;
        int minX = px * size;
        int minZ = pz * size;
        return "X " + minX + "~" + (minX + size - 1) + ", Z " + minZ + "~" + (minZ + size - 1);
    }

    // ---------- /땅팔기 ----------
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("플레이어만 사용할 수 있어요.");
            return true;
        }
        Plugin lc = landClaim();
        if (lc == null) {
            p.sendMessage(PREFIX + "§cLandClaim 플러그인이 있어야 땅을 팔 수 있어요.");
            return true;
        }

        Location loc = p.getLocation();
        String world = loc.getWorld().getName();
        int px = plotCoord(loc.getBlockX());
        int pz = plotCoord(loc.getBlockZ());

        try {
            Map.Entry<Object, Object> entry = findPlot(lc, world, px, pz);
            if (entry == null) {
                p.sendMessage(PREFIX + "§c여기는 주인이 없는 땅이에요.");
                return true;
            }
            UUID owner = (UUID) call(entry.getValue(), "owner");
            if (!owner.equals(p.getUniqueId())) {
                p.sendMessage(PREFIX + "§c내 땅이 아니에요. (주인: " + call(entry.getValue(), "ownerName") + ")");
                return true;
            }
        } catch (ReflectiveOperationException | ClassCastException ex) {
            p.sendMessage(PREFIX + "§c땅 정보를 읽지 못했어요. LandClaim 버전을 확인해 주세요.");
            getLogger().warning("땅 정보 읽기 실패: " + ex);
            return true;
        }

        int sec = settings.getInt("confirm-seconds", 30);
        int refund = settings.getInt("refund.iron", 15);
        pending.put(p.getUniqueId(), new Pending(world, px, pz, System.currentTimeMillis() + sec * 1000L));
        p.sendMessage(PREFIX + "§e이 땅을 파시겠습니까? §7(4청크 / " + rangeText(px, pz) + ")");
        p.sendMessage("§f환급: §b철 주괴 " + refund + "개");
        p.sendMessage("§c팔면 이 땅의 보호가 사라져요. §a채팅창에 '예'라고 입력하면 팔려요. §7('아니오'는 취소, "
                + sec + "초 안에)");
        return true;
    }

    @EventHandler
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (!pending.containsKey(p.getUniqueId())) return;

        String msg = PlainTextComponentSerializer.plainText().serialize(e.message())
                .trim().replaceAll("[.!?~ ]+$", "");
        boolean yes = msg.equals("예") || msg.equals("네") || msg.equalsIgnoreCase("yes");
        boolean no = msg.equals("아니오") || msg.equals("아니요") || msg.equals("취소")
                || msg.equalsIgnoreCase("no");
        if (!yes && !no) return;

        e.setCancelled(true); // "예"가 채팅창에 보이지 않게
        Bukkit.getScheduler().runTask(this, () -> handleAnswer(p, yes));
    }

    private void handleAnswer(Player p, boolean yes) {
        Pending pd = pending.remove(p.getUniqueId());
        if (pd == null) return;

        if (!yes) {
            p.sendMessage(PREFIX + "판매를 취소했어요.");
            return;
        }
        if (System.currentTimeMillis() > pd.expiresAt()) {
            p.sendMessage(PREFIX + "§c시간이 지났어요. /땅팔기를 다시 입력해 주세요.");
            return;
        }
        Plugin lc = landClaim();
        if (lc == null) {
            p.sendMessage(PREFIX + "§cLandClaim 플러그인이 있어야 땅을 팔 수 있어요.");
            return;
        }

        try {
            Map.Entry<Object, Object> entry = findPlot(lc, pd.world(), pd.px(), pd.pz());
            if (entry == null || !p.getUniqueId().equals(call(entry.getValue(), "owner"))) {
                p.sendMessage(PREFIX + "§c이 땅은 이제 내 땅이 아니에요.");
                return;
            }
            landMap(lc).remove(entry.getKey());

            // LandClaim이 땅 목록 파일을 저장하게 함
            Method save = lc.getClass().getDeclaredMethod("savePlots");
            save.setAccessible(true);
            save.invoke(lc);
        } catch (ReflectiveOperationException | ClassCastException ex) {
            p.sendMessage(PREFIX + "§c땅을 파는 중 오류가 났어요. 관리자에게 알려주세요.");
            getLogger().warning("땅 팔기 실패: " + ex);
            return;
        }

        int refund = Math.max(0, settings.getInt("refund.iron", 15));
        if (refund > 0) give(p, Material.IRON_INGOT, refund);
        p.sendMessage(PREFIX + "§a땅을 팔았어요! §7(" + rangeText(pd.px(), pd.pz()) + ")");
        p.sendMessage("§f환급: 철 주괴 " + refund + "개");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        pending.remove(e.getPlayer().getUniqueId());
    }

    // ---------- 자동 재심기 ----------
    /** 남의 땅이 아닌지 확인 (LandClaim이 없으면 항상 허용) */
    private boolean mayUse(Player p, Block b) {
        Plugin lc = landClaim();
        if (lc == null) return true;
        try {
            Map.Entry<Object, Object> entry =
                    findPlot(lc, b.getWorld().getName(), plotCoord(b.getX()), plotCoord(b.getZ()));
            if (entry == null) return true;
            return p.getUniqueId().equals(call(entry.getValue(), "owner"));
        } catch (ReflectiveOperationException | ClassCastException ex) {
            return true;
        }
    }

    /** 다 자란 작물을 우클릭하면 수확하고 씨앗 하나를 써서 바로 다시 심음 */
    @EventHandler(ignoreCancelled = true)
    public void onHarvest(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND) return;
        if (!settings.getBoolean("auto-replant", true)) return;

        Block block = e.getClickedBlock();
        if (block == null) return;
        Material seed = SEEDS.get(block.getType());
        if (seed == null) return;
        if (!(block.getBlockData() instanceof Ageable crop) || crop.getAge() < crop.getMaximumAge()) return;

        Player p = e.getPlayer();
        if (!mayUse(p, block)) return; // 남의 땅이면 아무것도 안 함

        e.setCancelled(true);
        ItemStack hand = p.getInventory().getItemInMainHand();

        Collection<ItemStack> drops = block.getDrops(hand, p);
        List<ItemStack> out = new ArrayList<>();
        boolean replant = false;
        for (ItemStack it : drops) {
            ItemStack copy = it.clone();
            if (!replant && copy.getType() == seed && copy.getAmount() > 0) {
                copy.setAmount(copy.getAmount() - 1); // 수확물에서 씨앗 하나를 다시 심음
                replant = true;
            }
            if (copy.getAmount() > 0) out.add(copy);
        }
        // 수확물에 씨앗이 없으면 인벤토리에서 하나 사용
        if (!replant && count(p, seed) > 0) {
            take(p, seed, 1);
            replant = true;
        }

        Location dropLoc = block.getLocation().add(0.5, 0.3, 0.5);
        for (ItemStack it : out) {
            block.getWorld().dropItemNaturally(dropLoc, it);
        }

        if (replant) {
            crop.setAge(0);
            block.setBlockData(crop);
        } else {
            block.setType(Material.AIR);
        }
        p.swingMainHand();
    }

    // ---------- 인벤토리 ----------
    private int count(Player p, Material m) {
        int c = 0;
        for (ItemStack it : p.getInventory().getStorageContents()) {
            if (it != null && it.getType() == m) c += it.getAmount();
        }
        return c;
    }

    private void take(Player p, Material m, int amount) {
        int left = amount;
        ItemStack[] contents = p.getInventory().getStorageContents();
        for (int i = 0; i < contents.length && left > 0; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType() != m) continue;
            int remove = Math.min(it.getAmount(), left);
            it.setAmount(it.getAmount() - remove);
            if (it.getAmount() <= 0) contents[i] = null;
            left -= remove;
        }
        p.getInventory().setStorageContents(contents);
    }

    /** 인벤토리가 가득 차면 발밑에 떨어뜨림 */
    private void give(Player p, Material m, int amount) {
        int left = amount;
        while (left > 0) {
            int stack = Math.min(left, m.getMaxStackSize());
            Map<Integer, ItemStack> over = p.getInventory().addItem(new ItemStack(m, stack));
            for (ItemStack rest : over.values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), rest);
            }
            left -= stack;
        }
    }
}
