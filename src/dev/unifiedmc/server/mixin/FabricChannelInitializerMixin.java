package dev.unifiedmc.server.mixin;

import dev.unifiedmc.server.UnifiedMcServer;
import dev.unifiedmc.server.net.PortSharing;
import io.netty.channel.Channel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The same injection as {@link ChannelInitializerMixin}, under the name Fabric runs with.
 *
 * Intermediary calls Mojang's ServerConnectionListener {@code net.minecraft.class_3242}; the name
 * was read out of the remapped server jar, not guessed. {@code require = 0}, so a name that moves
 * costs the shared port rather than the server.
 */
@Mixin(targets = "net.minecraft.class_3242$1", remap = false)
public class FabricChannelInitializerMixin {
	@Inject(method = "initChannel", at = @At("TAIL"), require = 0)
	private void unifiedmc$sniffProtocol(Channel channel, CallbackInfo callback) {
		// Nothing this mod does may cost somebody a connection to the game.
		try {
			PortSharing sniffer = UnifiedMcServer.newPortSharingHandler();
			if (sniffer != null) {
				channel.pipeline().addFirst("unifiedmc-sniffer", sniffer);
			}
		} catch (Throwable failure) {
			UnifiedMcServer.reportSnifferFailure(failure);
		}
	}
}
