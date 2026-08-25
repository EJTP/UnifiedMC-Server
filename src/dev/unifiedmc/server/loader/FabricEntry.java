package dev.unifiedmc.server.loader;

import dev.unifiedmc.server.UnifiedMcServer;
import net.fabricmc.api.DedicatedServerModInitializer;

/**
 * The Fabric way in, and Quilt's too - Quilt loads a Fabric mod as it is.
 *
 * DedicatedServerModInitializer rather than ModInitializer: there is nothing here for a client,
 * and a mod that announces itself as server-only is one a client never has to be given.
 */
public class FabricEntry implements DedicatedServerModInitializer {
	@Override
	public void onInitializeServer() {
		// Fabric has its own copy of the sniffer mixin, targeting the intermediary name.
		UnifiedMcServer.boot(true);
	}
}
