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
 * The target is Minecraft's anonymous ChannelInitializer, addressed by name because that is
 * all a mixin needs - and the method being injected into, {@code initChannel(Channel)}, is
 * Netty's signature rather than Minecraft's. That is what keeps this mod compilable against
 * Netty and the mixin annotations alone, with no Minecraft on the compile classpath.
 *
 * NeoForge runs with Mojang's own names, so the target string is stable across builds. It is
 * still a name in a string: if a Minecraft update moves that class, the mixin fails to apply
 * and the mod falls back to its own port rather than taking the server down.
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
