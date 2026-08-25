package dev.unifiedmc.server.loader;

import dev.unifiedmc.server.UnifiedMcServer;
import net.neoforged.fml.common.Mod;

/**
 * The NeoForge way in. A loader entry point is the one part of a mod that cannot be shared.
 */
@Mod("unifiedmc")
public class NeoForgeEntry {
	public NeoForgeEntry() {
		// NeoForge runs with Mojang's names, which is what the sniffer's mixin targets.
		UnifiedMcServer.boot(true);
	}
}
