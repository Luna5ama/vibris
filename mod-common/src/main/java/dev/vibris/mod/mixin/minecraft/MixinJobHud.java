package dev.vibris.mod.mixin.minecraft;

import dev.vibris.mod.IrisVibrisLifecycle;
import net.minecraft.client.gui.Gui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Gui.class)
public abstract class MixinJobHud {
	@Inject(method = {"render", "renderSavingIndicator", "renderDebugOverlay", "renderDeferredSubtitles"},
		at = @At("HEAD"), cancellable = true, require = 4, expect = 4)
	private void vibris$suppressHud(CallbackInfo ci) {
		if (IrisVibrisLifecycle.suppressJobHud()) ci.cancel();
	}
}
