package dev.unifiedmc.server.mixin;

import dev.unifiedmc.server.UnifiedMcServer;
import dev.unifiedmc.server.net.PortSharing;
import io.netty.channel.Channel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Puts the protocol sniffer at the front of every incoming connection.
 *
 * The target is addressed by name, and {@code initChannel} is Netty's signature - which is what
 * keeps this compilable without Minecraft on the classpath. {@code require = 0}, so a name that
 * moves costs the shared port rather than the server.
 */
@Mixin(targets = "net.minecraft.server.network.ServerConnectionListener$1", remap = false)
public class ChannelInitializerMixin {
	@Inject(method = "initChannel", at = @At("TAIL"), require = 0)
	private void unifiedmc$sniffProtocol(Channel channel, CallbackInfo callback) {
		// Nothing this mod does may cost somebody a connection to the game. Whatever goes wrong
		// here, the pipeline is left as Minecraft built it and the player still gets in.
		try {
			PortSharing sniffer = UnifiedMcServer.newPortSharingHandler();
			if (sniffer != null) {
				// first: it has to see the bytes before Minecraft's decoders do
				channel.pipeline().addFirst("unifiedmc-sniffer", sniffer);
			}
		} catch (Throwable failure) {
			UnifiedMcServer.reportSnifferFailure(failure);
		}
	}
}
