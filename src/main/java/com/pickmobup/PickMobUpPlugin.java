package com.pickmobup;

import com.pickmobup.carry.CarryManager;
import com.pickmobup.command.PickMobUpCommand;
import com.pickmobup.config.Lang;
import com.pickmobup.config.PluginConfig;
import com.pickmobup.listener.CleanupListener;
import com.pickmobup.listener.InteractListener;
import com.pickmobup.listener.SneakListener;
import com.pickmobup.message.MessageService;
import com.tcoded.folialib.FoliaLib;
import org.bukkit.World;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;

public final class PickMobUpPlugin extends JavaPlugin {

    private FoliaLib foliaLib;
    private PluginConfig pluginConfig;
    private Lang lang;
    private MessageService messages;
    private CarryManager carryManager;
    private boolean packetEventsAvailable;

    @Override
    public void onEnable() {
        this.foliaLib = new FoliaLib(this);

        saveDefaultConfig();
        this.pluginConfig = new PluginConfig(this);
        this.lang = new Lang(this);
        String problem = yamlProblem();
        if (problem != null) {
            // Nothing earlier to keep: Bukkit falls back to the bundled defaults (every world allowed).
            getLogger().severe(problem + " - ใช้ค่าเริ่มต้นของปลั๊กอินแทน (เปิดทุกโลก, entity-filter เริ่มต้น)"
                    + " จนกว่าจะแก้ไฟล์แล้ว /pmu reload");
        }
        loadAll();

        PluginManager pm = getServer().getPluginManager();
        this.packetEventsAvailable = pm.isPluginEnabled("packetevents") || pm.isPluginEnabled("PacketEvents");

        this.messages = new MessageService(this);
        this.carryManager = new CarryManager(this);

        pm.registerEvents(new InteractListener(carryManager), this);
        pm.registerEvents(new SneakListener(carryManager), this);
        pm.registerEvents(new CleanupListener(carryManager), this);

        // Entities loaded before we enabled (e.g. spawn chunks) never fire EntitiesLoadEvent for us.
        // Folia has no safe way to walk every region's entities from here; those recover on next load.
        if (!foliaLib.isFolia()) {
            for (World world : getServer().getWorlds()) {
                for (Entity entity : world.getEntities()) {
                    carryManager.recoverIfOrphaned(entity);
                }
            }
        }

        PickMobUpCommand command = new PickMobUpCommand(this);
        if (getCommand("pickmobup") != null) {
            getCommand("pickmobup").setExecutor(command);
            getCommand("pickmobup").setTabCompleter(command);
        }

        getLogger().info("PickMobUp เปิดใช้งานแล้ว (รองรับ Folia). PacketEvents=" + packetEventsAvailable
                + ", mount-mode=" + pluginConfig.mountMode());
    }

    @Override
    public void onDisable() {
        if (carryManager != null) {
            carryManager.dropAll();
        }
    }

    /**
     * Re-read config.yml and lang.yml. Returns false, keeping the current settings, if either
     * file has a YAML error.
     */
    public boolean reloadAll() {
        String problem = yamlProblem();
        if (problem != null) {
            getLogger().severe(problem + " - ยังใช้ค่าเดิมอยู่");
            return false;
        }
        loadAll();
        return true;
    }

    private void loadAll() {
        reloadConfig();
        pluginConfig.load();
        lang.load();
    }

    /**
     * reloadConfig() and YamlConfiguration.loadConfiguration only log a YAML error and carry on
     * with an empty file over the bundled defaults (every world allowed, the default filter),
     * so parse the files ourselves first. Returns what is wrong, or null.
     */
    private String yamlProblem() {
        for (String name : new String[] {"config.yml", "lang.yml"}) {
            File file = new File(getDataFolder(), name);
            if (!file.isFile()) {
                continue; // a missing file is re-created / falls back to the bundled one
            }
            try {
                new YamlConfiguration().load(file);
            } catch (IOException | InvalidConfigurationException e) {
                return name + " โหลดไม่ได้: " + e.getMessage();
            }
        }
        return null;
    }

    public FoliaLib getFoliaLib() {
        return foliaLib;
    }

    public PluginConfig config() {
        return pluginConfig;
    }

    public Lang lang() {
        return lang;
    }

    public MessageService messages() {
        return messages;
    }

    public boolean isPacketEventsAvailable() {
        return packetEventsAvailable;
    }
}
