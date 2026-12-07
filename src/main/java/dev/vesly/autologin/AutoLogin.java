package dev.vesly.autologin;

import com.zenith.plugin.api.PluginAPI;
import com.zenith.plugin.api.ZenithProxyPlugin;

import java.io.IOException;

public final class AutoLogin implements ZenithProxyPlugin {
    @Override public void onLoad(PluginAPI api) {
        var files = new PrivateFiles(PrivateFiles.DIRECTORY);
        var config = new Settings.File(files);
        var engine = new AuthEngine(new Vault(files));
        try {
            engine.replace(config.load());
        } catch (IOException | RuntimeException invalid) {
            api.getLogger().warn("AutoLogin configuration unavailable; automation is disabled. Use autologin config validate.");
        }
        api.registerModule(new AutoLoginModule(engine));
        api.registerCommand(new AutoLoginCommand(engine, config));
    }
}
