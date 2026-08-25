package dev.unifiedmc.server.loader;

import dev.unifiedmc.server.UnifiedMcServer;
import net.fabricmc.api.DedicatedServerModInitializer;

/**
 * The Fabric way in, and Quilt's too. DedicatedServerModInitializer, because there is nothing
 * here for a client.
 */
public class FabricEntry implements DedicatedServerModInitializer {
	@Override
	public void onInitializeServer() {
		// Fabric has its own copy of the sniffer mixin, targeting the intermediary name.
		UnifiedMcServer.boot(true);
	}
}
