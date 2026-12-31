package me.musicdisc;

import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.Jukebox;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class MusicDiscPlugin extends JavaPlugin implements Listener {

    private static final class Session {
        final String url;
        AudioPlayer player;

        Session(String url) {
            this.url = url;
        }
    }

    private final Map<Block, Session> sessions = new HashMap<>();
    private final AudioLoader loader = new AudioLoader();
    private final VoiceAddon voice = new VoiceAddon();
    private NamespacedKey urlKey;

    // Последние 5 треков, чтобы не качать их заново
    private final Map<String, short[]> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, short[]> eldest) {
            return size() > 5;
        }
    };

    @Override
    public void onEnable() {
        urlKey = new NamespacedKey(this, "url");
        BukkitVoicechatService service = getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            getLogger().severe("Simple Voice Chat не найден!");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        service.registerPlugin(voice);
        getServer().getPluginManager().registerEvents(this, this);
        // Раз в полсекунды проверяем: пластинку могли вынуть или проигрыватель сломать
        getServer().getScheduler().runTaskTimer(this, () -> {
            for (Block block : new ArrayList<>(sessions.keySet())) sync(block);
        }, 10L, 10L);
    }

    @Override
    public void onDisable() {
        sessions.values().forEach(this::stop);
        sessions.clear();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Команда только для игроков.");
            return true;
        }
        if (args.length != 1) return false;

        ItemStack item = player.getInventory().getItemInMainHand();
        if (!item.getType().name().startsWith("MUSIC_DISC_")) {
            error(player, "Возьми пластинку в руку.");
            return true;
        }
        ItemMeta meta = item.getItemMeta();
        if (args[0].equalsIgnoreCase("clear")) {
            meta.getPersistentDataContainer().remove(urlKey);
            meta.lore(null);
            item.setItemMeta(meta);
            player.sendMessage(Component.text("Пластинка очищена.", NamedTextColor.YELLOW));
            return true;
        }
        String url = args[0];
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            error(player, "Ссылка должна начинаться с http:// или https://");
            return true;
        }
        meta.getPersistentDataContainer().set(urlKey, PersistentDataType.STRING, url);
        meta.lore(List.of(Component.text("Своя музыка", NamedTextColor.AQUA)));
        item.setItemMeta(meta);
        player.sendMessage(Component.text("Готово! Вставь пластинку в проигрыватель.", NamedTextColor.GREEN));
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClick(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || block == null
                || !(block.getState() instanceof Jukebox)) return;
        // Пластинка появится в проигрывателе только на следующем тике
        getServer().getScheduler().runTask(this, () -> sync(block));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent event) {
        if (event.getDestination().getHolder() instanceof Jukebox jukebox) {
            Block block = jukebox.getBlock();
            getServer().getScheduler().runTask(this, () -> sync(block));
        }
    }

    /** Приводит музыку в соответствие с тем, что сейчас лежит в проигрывателе. */
    private void sync(Block block) {
        String url = null;
        Jukebox jukebox = null;
        if (block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)
                && block.getState() instanceof Jukebox state) {
            jukebox = state;
            ItemStack record = state.getRecord();
            if (record.hasItemMeta()) {
                url = record.getItemMeta().getPersistentDataContainer().get(urlKey, PersistentDataType.STRING);
            }
        }
        Session current = sessions.get(block);
        if (current != null && current.url.equals(url)) return;
        if (current != null) {
            stop(current);
            sessions.remove(block);
        }
        if (url == null) return;

        jukebox.stopPlaying(); // глушим обычную музыку пластинки
        Session session = new Session(url);
        sessions.put(block, session);
        start(block, session);
    }

    private void start(Block block, Session session) {
        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            try {
                short[] audio;
                synchronized (cache) {
                    audio = cache.get(session.url);
                }
                if (audio == null) {
                    audio = loader.load(session.url);
                    synchronized (cache) {
                        cache.put(session.url, audio);
                    }
                }
                short[] ready = audio;
                getServer().getScheduler().runTask(this, () -> {
                    if (sessions.get(block) != session) return; // пластинку уже вынули
                    session.player = voice.play(block, ready);
                    if (session.player == null) {
                        getLogger().warning("Голосовой чат не готов, музыка не запущена.");
                    }
                });
            } catch (Exception e) {
                getLogger().warning("Не удалось загрузить " + session.url + ": " + e.getMessage());
                getServer().getScheduler().runTask(this, () -> block.getWorld()
                        .getNearbyPlayers(block.getLocation(), 16)
                        .forEach(p -> error(p, "Не удалось включить музыку: " + e.getMessage())));
            }
        });
    }

    private void stop(Session session) {
        if (session.player != null) session.player.stopPlaying();
    }

    private void error(Player player, String text) {
        player.sendMessage(Component.text(text, NamedTextColor.RED));
    }
}
